package kinuvo.gateways.http

import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kinuvo.protocol.Api
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.ResumeEntry
import kinuvo.protocol.agui.ResumeStatus
import kinuvo.protocol.agui.RunAgentInput
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.RespondBatchParams
import kinuvo.protocol.approval.InteractionResponse
import kinuvo.protocol.connection.PresenceParams
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SendDelivery
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.RunPosition
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionUpdate
import kinuvo.protocol.session.SubscribeParams
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** What an accepted AG-UI run request streams back. */
internal sealed interface AgUiPlan {
    /** The run with [runId], or for a resume (null) the next run the Session starts. */
    data class Follow(val runId: String?, val buffered: List<SessionChange> = emptyList()) : AgUiPlan
    /** A queued message: a complete run with no content. */
    data object Contentless : AgUiPlan
}

/**
 * One AG-UI run request on a Session, through [runtime] alone: a private stream subscribes to the Session, then the new user message
 * is sent, or the interrupts named in `resume` are answered, and the Session's AG-UI events of that run are streamed back. The run is
 * reported under its admitted id, including the translator's continuation suffix.
 */
internal class AgUiRun(private val runtime: OperationRuntime, private val credential: Credential, private val agent: AgentId,
    private val session: SessionId, val stream: String, private val input: RunAgentInput) {

    /** Subscribes on [stream], whose updates arrive in [updates], then starts the run; a refusal is the error to answer with. */
    suspend fun start(updates: ReceiveChannel<SessionUpdate>): Result<AgUiPlan> {
        // The caller watches the Session while its run streams, so a foreground-only Server doesn't stop it as unwatched.
        call(DeviceOperations.Presence, PresenceParams(true, session))
        call(SessionOperations.Subscribe, SubscribeParams(agent, session, limit = 1)).onFailure { return Result.failure(it) }
        val snapshot = (updates.receive().change as? SessionChange.Snapshot)?.snapshot ?: return refused(WireErrorCode.Internal, "The Session sent no snapshot")
        val state = snapshot.state
        val open = state.pending.filter { it.id !in state.interactionChildren }.associateBy { it.id.value }
        if (input.resume.isNotEmpty()) {
            if (open.isEmpty()) return refused(WireErrorCode.Conflict, "No interrupt is open")
            val named = input.resume.map { it.interruptId }
            if (named.toSet() != open.keys || named.size != open.size) return refused(WireErrorCode.InvalidParams, "Answer every open interrupt once: ${open.keys}")
            val answers = input.resume.map { entry -> entry to (answer(open.getValue(entry.interruptId), entry) ?: return refused(WireErrorCode.InvalidParams, "Invalid answer to ${entry.interruptId}")) }
            call(SessionOperations.RespondBatch, RespondBatchParams(session, answers.map { (entry, answer) -> InteractionResponse(InteractionId(entry.interruptId), answer) }))
                .onFailure { return Result.failure(it) }
            return Result.success(AgUiPlan.Follow(null))
        }
        val text = userText() ?: return refused(WireErrorCode.InvalidParams, "The last message must be the new user message, as text")
        val sent = call(ChatOperations.Send, SendParams(agent, session, text, submissionId = input.runId, delivery = SendDelivery.QueueIfBusy, requireNoInterrupts = true)).getOrElse { return Result.failure(it) }
        if (sent.queued) return Result.success(AgUiPlan.Contentless)
        // A second snapshot is an ordered cutoff after admission, including an already completed retry.
        call(SessionOperations.Subscribe, SubscribeParams(agent, session, limit = 1)).onFailure { return Result.failure(it) }
        val buffered = mutableListOf<SessionChange>(SessionChange.Continued(run = snapshot.run))
        while (true) {
            val change = updates.receive().change
            if (change is SessionChange.Snapshot) break
            buffered += change
        }
        val started = buffered.flatMap { change ->
            when (change) {
                is SessionChange.Run -> listOf(change.event)
                is SessionChange.Continued -> change.run.map { it.event }
                else -> emptyList()
            }
        }.filterIsInstance<AgUiEvent.RunStarted>().firstOrNull {
            it.runId == sent.runId.value || it.runId.removePrefix("${sent.runId.value}~").toIntOrNull() != null && it.runId.startsWith("${sent.runId.value}~")
        }
        val admitted = buffered.any { change ->
            change is SessionChange.Entry && (change.entry as? SessionEntry.RunStarted)?.runId == sent.runId.value ||
                change is SessionChange.Item && (change.event as? AgentEvent.RunError)?.runId == sent.runId
        }
        return Result.success(if (started != null || admitted) AgUiPlan.Follow(started?.runId ?: sent.runId.value, buffered) else AgUiPlan.Contentless)
    }

    /** Writes [plan]'s events to [out] as AG-UI SSE, until its run ends; a comment every [heartbeat] keeps the connection alive. */
    suspend fun write(plan: AgUiPlan, updates: ReceiveChannel<SessionUpdate>, out: ByteWriteChannel, heartbeat: Duration, invalid: Deferred<Unit>) = coroutineScope {
        val writer = async { writeEvents(plan, updates, out, heartbeat, invalid) }
        try {
            select {
                invalid.onAwait {
                    writer.cancelAndJoin()
                    withTimeout(1.seconds) { out.event(AgUiEvent.RunError("Invalid or expired Device credential", WireErrorCode.Unauthenticated)) }
                }
                writer.onAwait {}
            }
        } finally { writer.cancel() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun writeEvents(plan: AgUiPlan, updates: ReceiveChannel<SessionUpdate>, out: ByteWriteChannel, heartbeat: Duration, invalid: Deferred<Unit>) {
        suspend fun emit(event: AgUiEvent) {
            if (invalid.isCompleted || runtime.capabilities(credential) == null) awaitCancellation()
            out.event(event)
        }
        suspend fun alone(end: AgUiEvent) {
            emit(AgUiEvent.RunStarted(input.threadId, input.runId))
            emit(if (end is AgUiEvent.RunFinished) end.copy(runId = input.runId) else end)
        }
        if (plan is AgUiPlan.Contentless) return alone(AgUiEvent.RunFinished(input.threadId, "", RunOutcome.Success()))
        val follow = plan as AgUiPlan.Follow
        val runId = follow.runId
        val buffered = ArrayDeque(follow.buffered)
        var started = false
        var position: RunPosition? = null
        while (true) {
            val next = if (buffered.isEmpty()) select<ChannelResult<SessionUpdate>?> {
                updates.onReceiveCatching { it }
                onTimeout(heartbeat) { null }
            } else null
            val saved = buffered.removeFirstOrNull()
            if (next == null && saved == null) { out.writeStringUtf8(":\n\n"); out.flush(); continue }
            val change = saved ?: next?.getOrNull()?.change ?: run {
                val error = AgUiEvent.RunError("The Session's event stream ended", "kinuvo:stream_ended")
                return if (started) emit(error) else alone(error)
            }
            val events = when (change) {
                is SessionChange.Run -> listOf(change)
                is SessionChange.Continued -> if (saved != null || runId == null) change.run else emptyList()
                is SessionChange.Item -> {
                    if (!started) when (val event = change.event) {
                        // Failed before it opened, or a resumed run that ended without reopening (stopped while waiting).
                        is AgentEvent.RunError -> if (runId == null || event.runId.value == runId) return alone(AgUiEvent.RunError(event.message))
                        is AgentEvent.RunFinished -> if (runId == null || event.runId.value == runId)
                            return alone(AgUiEvent.RunFinished(input.threadId, "", if (event.cancelled) RunOutcome.Cancelled else RunOutcome.Success()))
                        AgentEvent.Idle -> if (runId == null) return alone(AgUiEvent.RunFinished(input.threadId, "", RunOutcome.Cancelled))
                        else -> {}
                    }
                    emptyList()
                }
                else -> emptyList()
            }
            for (envelope in events) {
                val event = envelope.event
                if (!started) {
                    if (event !is AgUiEvent.RunStarted || runId != null && event.runId != runId) continue
                    position = RunPosition(event.runId)
                }
                val cursor = position ?: continue
                if (!cursor.accepts(envelope)) continue
                position = cursor.advance(envelope)
                started = true
                emit(event)
                if (event is AgUiEvent.RunFinished || event is AgUiEvent.RunError) return
            }
        }
    }

    private fun userText(): String? {
        val last = input.messages.lastOrNull() ?: return null
        if ((last["role"] as? JsonPrimitive)?.contentOrNull != "user") return null
        return when (val content = last["content"]) {
            is JsonPrimitive -> content.contentOrNull
            is JsonArray -> content.map { part ->
                val text = part as? JsonObject ?: return null
                if ((text["type"] as? JsonPrimitive)?.contentOrNull != "text") return null
                (text["text"] as? JsonPrimitive)?.contentOrNull ?: return null
            }.joinToString("\n")
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

    private suspend fun <P, R> call(type: RequestType<P, R>, params: P): Result<R> =
        when (val outcome = runtime.invoke(type.name, ProtocolJson.encodeToJsonElement(type.params, params), credential, stream)) {
            is Outcome.Ok -> Result.success(ProtocolJson.decodeFromJsonElement(type.result, outcome.value))
            is Outcome.Failed -> Result.failure(AgUiRefusal(outcome.error))
        }

    private fun refused(code: String, message: String) = Result.failure<AgUiPlan>(AgUiRefusal(WireError(code, message)))
}

/** A run request the Server refused before anything was streamed. */
internal class AgUiRefusal(val error: WireError) : Exception(error.message)

/** The Kinuvo answer [entry] gives [interaction]; null when its payload doesn't fit. */
internal fun answer(interaction: PendingInteraction, entry: ResumeEntry): InteractionAnswer? {
    val cancelled = entry.status == ResumeStatus.Cancelled
    val payload = entry.payload as? JsonObject
    return when (interaction) {
        is PendingInteraction.Approval -> InteractionAnswer.Approval(if (cancelled) ApprovalDecision.Deny() else when ((payload?.get("decision") as? JsonPrimitive)?.contentOrNull) {
            "allow_once" -> ApprovalDecision.AllowOnce
            "allow_session" -> ApprovalDecision.AllowForSession
            "always_allow" -> ApprovalDecision.AlwaysAllow
            "deny" -> ApprovalDecision.Deny((payload["note"] as? JsonPrimitive)?.contentOrNull)
            else -> return null
        })
        is PendingInteraction.Questions -> InteractionAnswer.Questions(if (cancelled) null else (payload ?: return null).mapValues { (_, value) ->
            when (value) {
                is JsonArray -> value.map { (it as? JsonPrimitive)?.contentOrNull ?: return null }
                is JsonPrimitive -> listOfNotNull(value.contentOrNull)
                else -> return null
            }
        })
        is PendingInteraction.Connect -> if (cancelled) InteractionAnswer.Connect(false)
            else InteractionAnswer.Connect((payload?.get("connected") as? JsonPrimitive)?.booleanOrNull ?: return null, (payload["error"] as? JsonPrimitive)?.contentOrNull)
        is PendingInteraction.HarnessApproval, is PendingInteraction.OpenLink, is PendingInteraction.Unsupported ->
            InteractionAnswer.Harness(if (cancelled) JsonNull else entry.payload ?: JsonNull)
    }
}

private suspend fun ByteWriteChannel.event(event: AgUiEvent) {
    writeStringUtf8("data: ${ProtocolJson.encodeToString(AgUiEvent.serializer(), event)}\n\n")
    flush()
}

/** The Session updates of [session] among a stream's events. */
internal fun sessionUpdate(name: String, payload: JsonElement, session: SessionId): SessionUpdate? =
    if (name != Api.Update.name) null else ProtocolJson.decodeFromJsonElement(SessionUpdate.serializer(), payload).takeIf { it.sessionId == session }
