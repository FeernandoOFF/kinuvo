package kinuvo.server.execution

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.server.AgentError
import kinuvo.server.ServerError
import kinuvo.server.SessionError
import kinuvo.server.throwing
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.harness.Agent
import kinuvo.harness.ExecutionDispatch
import kinuvo.harness.ExecutionInput
import kinuvo.harness.RunKind
import kinuvo.harness.ToolReports
import kinuvo.server.AgentRuntime
import kinuvo.server.Runs
import kinuvo.server.SubAgentWake
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

private val log = KotlinLogging.logger("kinuvo.server")

/** Runs the Server's own Agents: each turn is a [Runs] run that opens a Session of the built-in harness. */
class NativeExecution(
    private val harness: AgentRuntime,
    private val runs: Runs,
    private val scope: CoroutineScope,
    private val agent: suspend context(Raise<AgentError>) (AgentId) -> Agent,
    private val capabilities: () -> ServerCapabilities,
    private val ran: (Agent, SessionId) -> Unit,
    private val reported: suspend (sessionId: SessionId, text: String) -> Unit,
    journal: InboxJournal = MemoryInboxJournal(),
) : ExecutionDispatch {
    /** [params] is what a client sent, for the journal; null for runs the Server starts itself. */
    private data class Pending(val agent: Agent, val session: SessionId, val input: ExecutionInput, val message: QueuedMessage, val onEvent: suspend (AgentEvent) -> Unit, val kind: Runs.Kind, val unsteered: (suspend () -> Unit)? = null, val params: SendParams? = null)
    private val deliveryLock = Mutex()
    private class ChildReport(val agent: Agent, val take: suspend () -> SubAgentWake?, val restore: suspend (SubAgentWake, Exception?) -> Boolean)
    private val inbox = RunInbox<Pending, ChildReport>(journal) { p -> p.params?.let { InboxMessage(p.message.id, it, p.kind.name) } }
    internal var takeRetryWakes: suspend (SessionId) -> List<SubAgentWake> = { emptyList() }
    private val pumping = mutableSetOf<SessionId>()

    private suspend fun publishQueue(agent: AgentId, session: SessionId) {
        harness.log.publish(agent, session, AgentEvent.QueueChanged(inbox.queued(session).map { it.message }))
    }

    suspend fun cancelQueued(p: CancelQueuedParams) = deliveryLock.withLock {
        require(owner(p.sessionId) == p.agentId) { "Session does not belong to this Agent" }
        inbox.cancel(p.sessionId) { it.message.id == p.id }
        publishQueue(p.agentId, p.sessionId)
    }

    /** Queues again what [record] journalled before the Server stopped, and delivers it. */
    internal suspend fun recover(record: InboxRecord) {
        val agent = runCatching { throwing<AgentError, _> { agent(record.agentId) } }.getOrNull() ?: return
        val items = record.queued.mapNotNull { message ->
            try { throwing<ServerError, _> { prepare(message.params.copy(delivery = SendDelivery.Queue), null, {}, Runs.Kind.entries.firstOrNull { it.name == message.kind } ?: Runs.Kind.User, null, RunId(message.id)).first } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { log.warn(e) { "Queued message ${message.id} could not be restored in Session ${record.sessionId}" }; null }
        }
        deliveryLock.withLock {
            items.forEach { inbox.enqueue(agent.id, record.sessionId, it) }
            publishQueue(agent.id, record.sessionId)
            pump(record.sessionId)
        }
    }

    internal fun owe(agent: AgentId, sessionId: SessionId, children: Collection<String>) = inbox.owe(agent, sessionId, children)

    internal fun delivered(sessionId: SessionId, children: Collection<String>) = inbox.delivered(sessionId, children)

    internal suspend fun forget(agent: AgentId, sessionId: SessionId) = deliveryLock.withLock { inbox.forget(agent, sessionId) }

    private fun pump(session: SessionId) {
        if (!pumping.add(session)) return
        scope.launch {
            try {
                while (true) {
                    runs.join(session)
                    harness.interactions.awaitClear(session)
                    val started = deliveryLock.withLock {
                        if (runs.isActive(session) || harness.interactions.open(session)) return@withLock true
                        inbox.takeWake(session)?.let { pending ->
                            inbox.settleWake(session)
                            val wake = pending.take()
                            if (wake != null) {
                                inbox.delivered(session, wake.children)
                                val runId = RunId(Uuid.random().toString())
                                suspend fun restore(error: Exception?): Boolean {
                                    inbox.owe(pending.agent.id, session, wake.children)
                                    return pending.restore(wake, error)
                                }
                                suspend fun failed(error: Exception) {
                                    if (restore(error)) {
                                        harness.log.publish(pending.agent.id, session, AgentEvent.RunStarted(runId))
                                        harness.log.publish(pending.agent.id, session, AgentEvent.RunError(runId, error.message ?: error.toString()))
                                    }
                                }
                                try {
                                    startReport(pending.agent, session, harness.uiCatalogs.forRun(), wake = wake, runId = runId, onSetupFailure = ::failed)
                                    return@withLock true
                                } catch (e: Exception) {
                                    ensureActive()
                                    if (e is Runs.StoppedBeforeStart || e is CancellationException) restore(null)
                                    else failed(e)
                                    log.warn(e) { "Sub-agent report could not start in Session $session" }
                                }
                            }
                        }
                        val next = inbox.take(session) ?: return@withLock false
                        publishQueue(next.agent.id, session)
                        try { start(next) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { harness.log.publish(next.agent.id, session, AgentEvent.RunError(requireNotNull(next.input.runId), e.message ?: "Queued message failed")) }
                        true
                    }
                    if (!started) break
                }
            } finally {
                deliveryLock.withLock {
                    pumping.remove(session)
                    if (inbox.hasWake(session) || (!inbox.paused(session) && inbox.hasQueued(session))) pump(session)
                }
            }
        }
    }

    /** Marks a coroutine that holds [deliveryLock] while it starts a run. */
    private object Delivering : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<Delivering>
    }

    /** [block] under [deliveryLock], unless this coroutine holds it already: a run stopped while set up ends inside [start]. */
    private suspend fun <T> delivering(block: suspend () -> T): T =
        if (currentCoroutineContext()[Delivering.Key] != null) block() else deliveryLock.withLock { block() }

    /** Starts [p]; callers hold [deliveryLock]. */
    private suspend fun start(p: Pending, wake: SubAgentWake? = null): Runs.Run {
        check(!runs.isActive(p.session)) { "A run is already active in this session" }
        inbox.openSteering(p.agent.id, p.session)
        var startingWake = wake
        try {
            return withContext(Delivering) { runs.start(p.agent, p.session, p.input.copy(steering = {
                deliveryLock.withLock {
                    inbox.drainSteering(p.session).map { pending ->
                        val kind = pending.input.kind as RunKind.Chat
                        SessionEntry.UserMessage(pending.input.text, null, kind.attachments, kind.voice, action = pending.input.action, inputs = pending.input.inputs)
                    } + buildList<SessionEntry> {
                        startingWake?.let { add(it.report) }
                        startingWake = null
                        if (p.kind == Runs.Kind.User) takeRetryWakes(p.session).forEach { inbox.delivered(p.session, it.children); add(it.report) }
                        inbox.takeWake(p.session)?.also { inbox.settleWake(p.session) }?.take?.invoke()?.let {
                            inbox.delivered(p.session, it.children)
                            add(it.report)
                        }
                    }
                }
            }), kind = p.kind, reserved = {
                wake?.let { harness.log.appendAll(p.agent.id, p.session, listOf(it.saved)) }
            }, onEvent = p.onEvent, onDone = { stopped ->
                delivering {
                    val remaining = inbox.closeSteering(p.session)
                    inbox.requeue(p.agent.id, p.session, remaining.filter { it.unsteered == null })
                    if (!stopped) remaining.mapNotNull { it.unsteered }.forEach { fallback ->
                        scope.launch {
                            try { fallback() }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { log.warn(e) { "Sub-agent follow-up could not queue in Session ${p.session}" } }
                        }
                    }
                    if (stopped) {
                        inbox.pause(p.agent.id, p.session)
                        inbox.settleWake(p.session)
                    }
                    publishQueue(p.agent.id, p.session)
                    pump(p.session)
                }
                // Cancellation unwinds without a terminal event of its own, so a stale `running` flag or pending
                // interaction (e.g. an mcp_login Connect) would otherwise outlive the run that was holding it.
                if (stopped) harness.log.clearIfStopped(p.agent.id, p.session)
                ran(p.agent, p.session)
            }) }
        } catch (e: Exception) { inbox.closeSteering(p.session); throw e }
    }

    context(_: Raise<AgentError>)
    suspend fun open(agentId: AgentId): SessionInfo = harness.newSession(agent(agentId))

    override suspend fun create(agentId: AgentId): SessionInfo = throwing<AgentError, _> { open(agentId) }

    override suspend fun snapshot(agentId: AgentId, sessionId: SessionId): ExecutionSnapshot = throwing<AgentError, _> { snapshotOf(agentId, sessionId) }

    context(_: Raise<AgentError>)
    suspend fun snapshotOf(agentId: AgentId, sessionId: SessionId): ExecutionSnapshot {
        val snapshot = harness.log.executionSnapshot(agent(agentId), sessionId)
        return if (snapshot.phase == ExecutionPhase.Idle && runs.isActive(sessionId)) snapshot.copy(phase = ExecutionPhase.Running) else snapshot
    }

    suspend fun owner(sessionId: SessionId) = harness.store.agents().firstOrNull { a -> harness.store.sessions(a.id).any { it.id == sessionId } }?.id

    override suspend fun answer(answer: RespondParams): Boolean {
        owner(answer.sessionId) ?: return false
        val pending = harness.log.pending(answer.sessionId).firstOrNull { it.id == answer.requestId } ?: return false
        return harness.respondToTool(pending, answer.answer)
    }

    override suspend fun send(params: SendParams): SendResult = throwing<ServerError, _> { send(params, null) {} }

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun send(p: SendParams, requested: List<UiCatalog>?, runKind: Runs.Kind = Runs.Kind.User, onEvent: suspend (AgentEvent) -> Unit): SendResult =
        requireNotNull(send(p, requested, onEvent, runKind, unsteered = null))

    suspend fun trySteer(p: SendParams, allowed: suspend () -> Boolean, fallback: suspend () -> Unit): Boolean = throwing<ServerError, _> {
        send(p.copy(delivery = SendDelivery.Steer), null, {}, Runs.Kind.Child, unsteered = fallback, steerAllowed = allowed) != null
    }

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    private suspend fun send(p: SendParams, requested: List<UiCatalog>?, onEvent: suspend (AgentEvent) -> Unit, runKind: Runs.Kind, unsteered: (suspend () -> Unit)?, steerAllowed: suspend () -> Boolean = { true }): SendResult? {
        val (pending, activation) = prepare(p, requested, onEvent, runKind, unsteered, RunId(Uuid.random().toString()))
        val sessionId = pending.session
        val agent = pending.agent
        return deliveryLock.withLock {
            if (unsteered != null && (inbox.paused(sessionId) || !inbox.steerable(sessionId) || !runs.isActive(sessionId) || !steerAllowed())) return@withLock null
            when {
                p.delivery == SendDelivery.Steer && runs.isActive(sessionId) -> {
                    check(inbox.steerable(sessionId)) { "This run cannot take steering input" }
                    require(activation == null) { "Skill commands cannot steer a running turn" }
                    harness.log.updateDetails(agent.id, sessionId, settled = false)
                    inbox.steer(sessionId, pending)
                }
                p.delivery == SendDelivery.Queue || p.delivery == SendDelivery.Turn && harness.interactions.open(sessionId) -> {
                    inbox.enqueue(agent.id, sessionId, pending)
                    publishQueue(agent.id, sessionId)
                    pump(sessionId)
                }
                else -> {
                    inbox.resume(sessionId)
                    start(pending)
                }
            }
            SendResult(sessionId, requireNotNull(pending.input.runId), pending.message.text, activation)
        }
    }

    /** Checks and stages what [p] sends, as the run it would start under [id]. */
    context(_: Raise<AgentError>, _: Raise<SessionError>)
    private suspend fun prepare(p: SendParams, requested: List<UiCatalog>?, onEvent: suspend (AgentEvent) -> Unit, runKind: Runs.Kind, unsteered: (suspend () -> Unit)?, id: RunId): Pair<Pending, SessionEntry.Activation?> {
        val catalogs = requested ?: harness.uiCatalogs.forRun()
        val agent = agent(p.agentId)
        require(p.text.isNotBlank() || p.attachments.isNotEmpty()) { "Add a message or attachment" }
        check(p.attachments.isEmpty() || ServerFeature.Attachments in capabilities().features) { "Attachments are not available on this Server" }
        require(p.attachments.size <= MAX_ATTACHMENTS && p.attachments.distinct().size == p.attachments.size) { "Attach up to 4 different files" }
        val uploaded = withContext(Dispatchers.Default) { p.attachments.map(harness.attachments::get) }
        require(uploaded.sumOf { it.size } <= MAX_ATTACHMENT_TOTAL_BYTES) { "Attachments must total 20 MB or less" }
        val sessionId = p.sessionId?.also { id ->
            if (harness.store.sessions(agent.id).none { it.id == id }) raise(SessionError.NotOfAgent(id, agent.id))
        } ?: harness.newSession(agent).id
        val effective = harness.composer.capabilities(agent, sessionId, null, capabilities())
        effective.chat.requireReady()
        uploaded.forEach { attachment -> effective.attachment(attachment.mimeType).requireReady() }
        val attachments = stageLargeText(agent, uploaded, effective.stagesLargeText)
        val (activation, message) = (if (ServerFeature.Skills in capabilities().features) harness.slashActivation(agent, p.text) else null) ?: (null to p.text)
        val kind = RunKind.Chat(activation, attachments, p.voice, discovery = p.discovery && !p.voice && p.action == null && p.delivery == SendDelivery.Turn, catalogs = catalogs, reports = toolReports(agent, sessionId, catalogs))
        val pending = Pending(agent, sessionId, ExecutionInput(message, action = p.action, kind = kind, runId = id), QueuedMessage(id.value, message, attachments), onEvent, runKind, unsteered,
            params = p.takeIf { unsteered == null }?.copy(sessionId = sessionId))
        return pending to activation
    }

    private suspend fun stageLargeText(agent: Agent, list: List<Attachment>, allowed: Boolean): List<Attachment> = list.map { a ->
        if (attachmentInput(a.mimeType) != "text" || a.size <= MAX_TEXT_ATTACHMENT_BYTES) a else {
            val stager = harness.attachmentStager?.takeIf { allowed } ?: throw IllegalArgumentException(LARGE_TEXT_NEEDS_EXEC)
            val bytes = withContext(Dispatchers.Default) { harness.attachments.bytes(a) }
            a.copy(path = requireNotNull(stager.stage(agent, "${a.id}-${a.name}", bytes)) { LARGE_TEXT_NEEDS_EXEC })
        }
    }

    internal suspend fun report(agentId: AgentId, sessionId: SessionId, take: suspend () -> SubAgentWake?, restore: suspend (SubAgentWake, Exception?) -> Boolean) {
        val agent = throwing<AgentError, _> { agent(agentId) }
        deliveryLock.withLock {
            inbox.offerWake(agent.id, sessionId, ChildReport(agent, take, restore))
            pump(sessionId)
        }
    }

    private suspend fun startReport(agent: Agent, sessionId: SessionId, catalogs: List<UiCatalog>, report: SessionEntry.ToolReport? = null, wake: SubAgentWake? = null, runId: RunId? = null, onSetupFailure: (suspend (Exception) -> Unit)? = null) {
        val kind = RunKind.Chat(report = report, catalogs = catalogs, reports = toolReports(agent, sessionId, catalogs))
        if (report != null) {
            try {
                runs.start(agent, sessionId, ExecutionInput("", kind = kind), queued = true, kind = Runs.Kind.Report, onEvent = { event ->
                    if (event is AgentEvent.TextMessageEnd) reported(sessionId, event.text)
                })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { log.warn(e) { "Background report could not start in Session $sessionId" } }
        } else {
            val input = ExecutionInput("", kind = kind, runId = runId, onSetupFailure = onSetupFailure)
            start(Pending(agent, sessionId, input, QueuedMessage(Uuid.random().toString(), ""), { event ->
                if (event is AgentEvent.TextMessageEnd) reported(sessionId, event.text)
            }, Runs.Kind.Wake), wake)
        }
    }

    private fun toolReports(agent: Agent, sessionId: SessionId, catalogs: List<UiCatalog>): ToolReports =
        ToolReports(scope) { startReport(agent, sessionId, catalogs, it) }

    override suspend fun stop(sessionId: SessionId) {
        deliveryLock.withLock {
            inbox.pause(null, sessionId)
            inbox.settleWake(sessionId)
            runs.stop(sessionId)
        }
    }
}

internal const val LARGE_TEXT_NEEDS_EXEC = "Large text files need an agent with exec and a model that can use tools (max 256 KB otherwise)"
