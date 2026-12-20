package kinuvo.server.execution

import kinuvo.protocol.agent.AgentError
import kinuvo.harness.ExecutionDispatch
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.agent.AgentId
import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.server.AgentRuntime
import kinuvo.server.SubAgents
import kinuvo.server.SubAgentWake
import kinuvo.server.Runs
import kinuvo.server.RunObserver
import kinuvo.server.SessionLog
import kinuvo.server.ServerError
import kinuvo.server.throwing
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val logger = KotlinLogging.logger("kinuvo.server")

/** The one way to run any Agent: sends each call to the built-in harness or to an external one, by who owns the Agent or Session. */
class AgentExecution internal constructor(
    private val registry: ExecutionRegistry,
    private val external: ExternalExecution,
    private val bindings: ExecutionBindings,
    private val native: NativeExecution,
    private val management: Mutex,
    private val runs: Runs,
    private val log: SessionLog,
    private val harness: AgentRuntime,
    private val workflowSurface: suspend (AgentId, SessionId, SurfaceAction) -> Boolean = { _, _, _ -> false },
    private val journal: InboxJournal,
) : ExecutionDispatch {
    var subAgents: SubAgents? = null
    private val receipts = harness.submissionReceipts

    /** Forgets an external Session's reported results once its run ends, then delivers what's next. */
    val observer: RunObserver get() = external.observer

    fun close() { native.close(); external.close() }

    /**
     * Restores what was journalled before the Server stopped, settled against each Session log, and delivers it: queued
     * messages, and a wake for children that ended meanwhile. Runs after startup recovery sealed interrupted runs.
     */
    suspend fun recoverInbox() {
        val records = journal.load()
        // A record that can't be restored is kept as it is rather than overwritten by new queue sends.
        journal.rejected().forEach(native::quarantine)
        for (record in records) {
            val id = record.sessionId
            try { native.restore(record, harness.store.entries(record.agentId, id)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                native.quarantine(id)
                logger.error(e) { "Inbox of Session $id could not be restored; its journal is kept as it was" }
                continue
            }
            try {
                if (record.stopped) subAgents?.markStopped(id)
                subAgents?.let { agents ->
                    val owed = owed(id)
                    if (owed.isNotEmpty()) delivered(id, owed - agents.recoverWake(record.agentId, id, owed))
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { logger.error(e) { "Owed Sub-agent results of Session $id could not be recovered" } }
            try {
                if (bindings.isBound(id)) external.deliverRestored(record) else native.deliverRestored(record)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { logger.error(e) { "Inbox of Session $id could not start delivering" } }
        }
    }

    /** Retries delivery that waited for readiness, e.g. once a model provider signed in. */
    suspend fun retry() = native.retry()

    internal suspend fun owed(id: SessionId) = native.owed(id)

    /** Journals Sub-agent results [id] is owed until a wake or a wait delivers them. */
    internal suspend fun owe(agent: AgentId, id: SessionId, children: Collection<String>) = native.owe(agent, id, children)

    internal suspend fun delivered(id: SessionId, children: Collection<String>) = native.delivered(id, children)

    /** Delivers what waits in external Session [id], e.g. once it was resumed. */
    internal suspend fun deliver(id: SessionId) = external.deliver(id)

    init {
        native.takeRetryWakes = { subAgents?.takeRetryWakes(it).orEmpty() }
    }

    suspend fun join(id: SessionId) = runs.join(id)

    internal suspend fun createChild(agent: AgentId, parent: SessionParent, settings: SessionSettings?): SessionInfo {
        val ceiling = log.storedSettings(parent.agentId, parent.sessionId).policyCeiling
        require(ceiling == null || registry.registration(agent) == null) { "This child harness cannot enforce the inherited Policy ceiling" }
        return if (registry.registration(agent) != null) management.withLock { bindings.create(agent, parent) }
        else log.createChild(agent, parent, ceiling?.let { (settings ?: SessionSettings()).copy(policyCeiling = it) } ?: settings, hidden = settings != null)
    }

    internal suspend fun trySteer(params: SendParams, allowed: suspend () -> Boolean, fallback: suspend () -> Unit): Boolean =
        !bindings.isBound(requireNotNull(params.sessionId)) && native.trySteer(params, allowed, fallback)

    internal suspend fun report(agent: AgentId, id: SessionId, take: suspend () -> SubAgentWake?, restore: suspend (SubAgentWake, Exception?) -> Boolean) {
        if (bindings.isBound(id)) external.report(agent, id, take, restore) else native.report(agent, id, take, restore)
    }

    private suspend fun forAgent(agentId: AgentId): ExecutionDispatch = if (registry.registration(agentId) != null) external else native

    private fun forSession(sessionId: SessionId): ExecutionDispatch = if (bindings.isBound(sessionId)) external else native

    context(_: Raise<AgentError>)
    suspend fun open(agentId: AgentId, claim: (suspend (SessionInfo) -> Unit)? = null): SessionInfo =
        if (registry.registration(agentId) != null) management.withLock { bindings.create(agentId, null, claim) } else native.open(agentId, claim)

    override suspend fun create(agentId: AgentId): SessionInfo = throwing<AgentError, _> { open(agentId) }

    override suspend fun snapshot(agentId: AgentId, sessionId: SessionId) = forAgent(agentId).snapshot(agentId, sessionId)

    context(_: Raise<SessionError>, _: Raise<AgentError>)
    suspend fun snapshot(sessionId: SessionId): ExecutionSnapshot =
        if (bindings.isBound(sessionId)) bindings.snapshot(sessionId) else native.snapshotOf(native.owner(sessionId) ?: raise(SessionError.Unknown), sessionId)

    /** Every answer, from any client, is staged in its run's interaction set and released with the rest of it. */
    override suspend fun answer(answer: RespondParams): Boolean {
        val target = subAgents?.target(answer)?.takeIf { child -> log.pending(child.sessionId).any { it.id == child.requestId } } ?: answer
        log.pending(target.sessionId).firstOrNull { it.id == target.requestId }?.let { harness.checkAnswer(it, target.answer, bindings.isBound(target.sessionId)) }
        return harness.interactions.respond(target, runs.isActive(target.sessionId), ::release)
    }

    context(_: Raise<SessionError>)
    suspend fun answerBatch(params: RespondBatchParams, management: Boolean, deviceId: String?) {
        val answers = params.answers.map { RespondParams(params.sessionId, it.requestId, it.answer, deviceId) }
        val settled = harness.interactions.respondBatch(params.sessionId, answers, { open ->
            for (answer in answers) {
                val pending = open.single { it.id == answer.requestId }
                if (!management && (answer.answer is InteractionAnswer.Approval || pending is PendingInteraction.Approval || pending is PendingInteraction.HarnessApproval))
                    raise(SessionError.ManagementRequired)
                val bound = bindings.isBound(params.sessionId)
                harness.checkAnswer(pending, answer.answer, bound)
                if (bound) bindings.validateAnswer(answer)
            }
        }, ::release)
        if (!settled) raise(SessionError.Conflict("The open interrupts changed"))
    }

    private suspend fun release(answer: RespondParams): Boolean {
        val request = log.pending(answer.sessionId).firstOrNull { it.id == answer.requestId }
        suspend fun record() { request?.let { log.appendToOwner(answer.sessionId, it.resolution(answer)) } }
        // Each decision and its answer go together, never one without the other if the caller is cancelled between.
        // The answer is claimed, so nothing else can settle the waiting tool: log the decision before it resumes.
        if (request != null && harness.toolWaiting(request, answer.answer))
            return withContext(NonCancellable) { record(); harness.respondToTool(request, answer.answer) }
        return withContext(NonCancellable) { forSession(answer.sessionId).answer(answer).also { if (it) recordAccepted(answer.sessionId, request, ::record) } }
    }

    /**
     * Logs a decision its harness already accepted. A write that fails isn't asked again: it is retried on the delivery backoff, and the Session
     * is told once the retries slow down.
     */
    private suspend fun recordAccepted(session: SessionId, request: PendingInteraction?, record: suspend () -> Unit) {
        try { return record() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { logger.warn { "Decision of Session $session could not be recorded; retrying: ${e.message}" } }
        runs.scope.launch {
            val backoff = Backoff(DeliveryRetry())
            while (!runs.isShut && !runs.isDeleted(session)) {
                if (backoff.failed(false)) runCatching { log.appendToOwner(session, SessionEntry.Notice("decision-unrecorded:${request?.id?.value}", "decision_unrecorded", "An approval was given, but it could not be recorded yet; retrying every few minutes.")) }
                    .onFailure { logger.warn { "Session $session couldn't be told its decision is unrecorded: ${it.message}" } }
                backoff.await()
                // A write that reached the log but failed after it isn't recorded twice.
                try { if (request == null || !log.decided(session, request.id.value)) record(); return@launch } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            }
        }
    }

    override suspend fun send(params: SendParams): SendResult = throwing<ServerError, _> { send(params, null) }

    internal suspend fun sendChild(params: SendParams): SendResult =
        throwing<ServerError, _> { send(params, null, Runs.Kind.Child) }

    /** [catalogs] are the Surface catalogs of the client sending, for the built-in harness. */
    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun send(sent: SendParams, catalogs: List<UiCatalog>?, kind: Runs.Kind = Runs.Kind.User, onEvent: suspend (AgentEvent) -> Unit = {}): SendResult {
        val isExternal = registry.registration(sent.agentId) != null
        val params = (if (isExternal) DeliveryCapabilities.External else DeliveryCapabilities.Builtin).admit(sent)
        val session = params.sessionId
        val action = params.action
        if (session != null && action != null && workflowSurface(params.agentId, session, action))
            return SendResult(session, RunId(Uuid.random().toString()), params.text)
        if (!isExternal) return native.send(params, catalogs, kind, onEvent)
        return management.withLock {
            receipts.get(sent)?.let { receipt ->
                require(bindings.isBound(requireNotNull(session)) && bindings.sessionAgent(session) == params.agentId) { "Session does not belong to this Agent" }
                if (!receipts.matches(receipt, sent)) raise(SessionError.Conflict("Submission identity reused with different content"))
                return@withLock receipts.result(receipt, sent)
            }
            if (params.requireNoInterrupts && session != null && harness.interactions.open(session))
                raise(SessionError.Conflict("Answer the open interrupts with resume"))
            external.send(params, kind) { result, write -> receipts.admit(harness.database, sent, result, write) }
        }
    }

    suspend fun cancelQueued(params: CancelQueuedParams) {
        if (!bindings.isBound(params.sessionId)) return native.cancelQueued(params)
        external.cancelQueued(params)
    }

    override suspend fun stop(sessionId: SessionId) {
        if (runs.isActive(sessionId)) harness.interactions.stop(sessionId)
        if (bindings.isBound(sessionId)) {
            external.stop(sessionId)
            subAgents?.cancelChildren(sessionId)
        } else {
            subAgents?.markStopped(sessionId)
            native.stop(sessionId)
            subAgents?.cancelChildren(sessionId)
        }
    }

    internal suspend fun delete(agent: AgentId, id: SessionId) {
        subAgents?.cancelChildren(id, deletingSession = true)
        val bound = bindings.isBound(id)
        if (!bound) native.stop(id)
        native.forget(agent, id)
        if (bound) management.withLock { external.delete(agent, id) } else runs.join(id)
    }
}

internal fun PendingInteraction.resolution(answer: RespondParams) = SessionEntry.InteractionResolved(
    id.value, summary(), answer.answer.decision(), answer.answeredBy,
    if (this is PendingInteraction.HarnessApproval) InteractionAuthority.Harness else InteractionAuthority.Kinuvo,
    when (this) {
        is PendingInteraction.Approval -> toolCallId.value
        is PendingInteraction.Questions -> toolCallId.value
        is PendingInteraction.Connect -> toolCallId.value
        else -> null
    },
    kind = kind(answer.answer),
)

private fun PendingInteraction.kind(answer: InteractionAnswer): DecisionKind? = when (answer) {
    is InteractionAnswer.Approval -> when (answer.decision) {
        ApprovalDecision.AllowOnce -> DecisionKind.AllowOnce
        ApprovalDecision.AllowForSession -> DecisionKind.AllowForSession
        ApprovalDecision.AlwaysAllow -> DecisionKind.AllowAlways
        is ApprovalDecision.Deny -> DecisionKind.RejectOnce
    }
    is InteractionAnswer.Harness -> {
        val chosen = (answer.answer as? JsonPrimitive)?.contentOrNull ?: (answer.answer as? JsonObject)?.let { (it["optionId"] as? JsonPrimitive)?.contentOrNull }
        if (this is PendingInteraction.HarnessApproval) DecisionKind.of(options.firstOrNull { it.id == chosen }?.kind)
        else if (this !is PendingInteraction.Approval) null
        else when (chosen) {
            "allow_session" -> DecisionKind.AllowForSession
            "always_allow" -> DecisionKind.AllowAlways
            "deny" -> DecisionKind.RejectOnce
            else -> DecisionKind.of(chosen)
        }
    }
    else -> null
}

private fun PendingInteraction.summary(): String = when (this) {
    is PendingInteraction.Approval -> reason ?: toolCallName
    is PendingInteraction.Questions -> title ?: questions.firstOrNull()?.label.orEmpty()
    is PendingInteraction.HarnessApproval -> title
    is PendingInteraction.OpenLink -> message
    is PendingInteraction.Unsupported -> message
    is PendingInteraction.Connect -> "Connect $server"
}

private fun InteractionAnswer.decision(): String = when (this) {
    is InteractionAnswer.Approval -> when (decision) {
        ApprovalDecision.AllowOnce -> "allow_once"
        ApprovalDecision.AllowForSession -> "allow_session"
        ApprovalDecision.AlwaysAllow -> "always_allow"
        is ApprovalDecision.Deny -> "deny"
    }
    is InteractionAnswer.Questions -> if (answers == null) "declined" else "answered"
    is InteractionAnswer.Harness -> (answer as? JsonPrimitive)?.contentOrNull ?: (answer as? JsonObject)?.let { (it["optionId"] as? JsonPrimitive)?.contentOrNull } ?: "answered"
    is InteractionAnswer.Connect -> if (connected) "connected" else "not_connected"
}
