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
import kinuvo.server.storage.SubmissionConsumption
import kinuvo.server.storage.SubmissionOutcome
import kotlin.concurrent.Volatile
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
class AgentExecution(
    private val registry: ExecutionRegistry,
    private val external: ExecutionCoordinator,
    private val native: NativeExecution,
    private val management: Mutex,
    private val runs: Runs,
    private val log: SessionLog,
    private val harness: AgentRuntime,
    private val workflowSurface: suspend (AgentId, SessionId, SurfaceAction) -> Boolean = { _, _, _ -> false },
    private val journal: InboxJournal,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob()),
) : ExecutionDispatch {
    var subAgents: SubAgents? = null

    private class ExternalWake(val take: suspend () -> SubAgentWake?, val restore: suspend (SubAgentWake, Exception?) -> Boolean)
    /** External Sessions' inboxes; native ones keep theirs in [native]. Guarded by [delivery]. */
    private val inbox = RunInbox<Unit, ExternalWake>(journal)
    private val delivery = Mutex()
    private val receipts = harness.submissionReceipts
    /** Orders a Stop's pause against the pump taking and starting a queued message. */
    private val admission = Mutex()
    /** Each running pump's retry state, so a new trigger can cut its wait short. */
    private val pumping = mutableMapOf<SessionId, Backoff>()
    /** Set as the Server shuts down, so queued messages stay journalled instead of racing closing harnesses. */
    @Volatile private var closing = false
    internal var retry = DeliveryRetry()

    fun close() { closing = true; native.close() }

    /**
     * Restores what was journalled before the Server stopped, settled against each Session log, and delivers it: queued
     * messages, and a wake for children that ended meanwhile. Runs after startup recovery sealed interrupted runs.
     */
    suspend fun recoverInbox() {
        val records = journal.load()
        // A record that can't be restored is kept as it is rather than overwritten by new queue sends.
        fun quarantine(id: SessionId) { inbox.quarantine(id); native.quarantine(id) }
        journal.rejected().forEach(::quarantine)
        for (record in records) {
            val id = record.sessionId
            val external = try {
                val entries = harness.store.entries(record.agentId, id)
                this.external.owns(id).also { owned ->
                    if (owned) delivery.withLock { inbox.restore(record); inbox.reconcile(id, entries) } else native.restore(record, entries)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                quarantine(id)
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
                if (external) delivery.withLock { publishQueue(record.agentId, id); pump(record.agentId, id) } else native.deliverRestored(record)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { logger.error(e) { "Inbox of Session $id could not start delivering" } }
        }
    }

    /** Forgets an external Session's reported results once its run ends, then delivers what's next. Claims are the pump's. */
    val observer = object : RunObserver {
        override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {
            if (!external.owns(session)) return
            val reported = if (inbox.owed(session).isEmpty()) emptySet() else reportedChildren(harness.store.entries(agent, session))
            delivery.withLock {
                try { inbox.delivered(session, reported) }
                catch (e: Exception) { logger.error(e) { "Inbox of Session $session could not forget reported results" } }
                if (!closing && (inbox.hasWake(session) || (!inbox.paused(session) && inbox.hasQueued(session)))) pump(agent, session)
            }
        }
    }

    /**
     * Settles external claim [message] once its send returned or failed: acked if the log shows its run took it (the
     * coordinator logs the user message before a send returns), put back if its send failed while delivery may not run, and otherwise
     * recorded as failed, then acked. Only this message's own claim is touched: the pump claims one at a time.
     */
    private suspend fun settle(agent: AgentId, id: SessionId, message: String, error: Exception?) {
        if (inbox.claims(id).none { it.message.id == message }) return
        when {
            admitted(harness.store.entries(agent, id), message) -> delivery.withLock { inbox.ack(id, message) }
            error != null && (closing || inbox.paused(id) || !ready(id) || external.isActive(id)) -> delivery.withLock { inbox.unclaim(id, message); publishQueue(agent, id) }
            else -> {
                val reason = error?.message ?: "Its run ended before taking it"
                delivery.withLock {
                    log.queuedFailed(agent, id, message, reason) { write ->
                        inbox.ack(id, message) { ack ->
                            receipts.settle(harness.database, id, message, SubmissionConsumption(null, null, SubmissionOutcome.Failed, reason)) { write(); ack() }
                        }
                    }
                }
            }
        }
    }

    /** Retries delivery that waited for readiness, e.g. once a model provider signed in. */
    suspend fun retry() = native.retry()

    internal suspend fun owed(id: SessionId) = if (external.owns(id)) inbox.owed(id) else native.owed(id)

    /** Journals Sub-agent results [id] is owed until a wake or a wait delivers them. */
    internal suspend fun owe(agent: AgentId, id: SessionId, children: Collection<String>) =
        if (external.owns(id)) inbox.owe(agent, id, children) else native.owe(agent, id, children)

    internal suspend fun delivered(id: SessionId, children: Collection<String>) =
        if (external.owns(id)) inbox.delivered(id, children) else native.delivered(id, children)

    private suspend fun ready(id: SessionId) = external.deliverable(id)

    /** Delivers what waits in external Session [id], e.g. once it was resumed. */
    internal suspend fun deliver(id: SessionId) = delivery.withLock {
        val agent = inbox.agent(id) ?: return@withLock
        if (inbox.hasWake(id) || (!inbox.paused(id) && inbox.hasQueued(id))) pump(agent, id)
    }

    private suspend fun publishQueue(agent: AgentId, id: SessionId) =
        log.publish(agent, id, AgentEvent.QueueChanged(inbox.queued(id).map { it.display }))

    /** Delivers [id]'s wake, then its queued messages, each once the external harness is idle with nothing to answer. */
    private fun pump(agent: AgentId, id: SessionId) {
        pumping[id]?.let { it.kick(); return }
        val backoff = Backoff(retry).also { pumping[id] = it }
        scope.launch {
            try {
                while (true) {
                    external.join(id)
                    harness.interactions.awaitClear(id)
                    backoff.await()
                    val more = try { management.withLock {
                        if (closing) return@withLock false
                        if (external.isActive(id) || harness.interactions.open(id)) return@withLock true
                        delivery.withLock { inbox.takeWake(id)?.also { inbox.settleWake(id) } }?.let { pending ->
                            val wake = pending.take()
                            if (wake != null) {
                                suspend fun restore(error: Exception?) { inbox.owe(agent, id, wake.children); pending.restore(wake, error) }
                                try { external.send(SendParams(agent, id, wake.report.content), wake.saved, onRejected = { restore(it) }, onStopped = { restore(null) }, kind = Runs.Kind.Wake) }
                                catch (e: CancellationException) { throw e }
                                catch (e: Exception) {
                                    withContext(NonCancellable) { restore(e) }
                                    logger.warn(e) { "Sub-agent report could not start in Session $id" }
                                }
                                return@withLock true
                            }
                        }
                        // A lost or closed execution keeps its queue until it is resumed.
                        // TODO(PR5): resume a lost external Session by itself when queued input waits for it.
                        // A claim left by a failed settle: its send is over, so the log tells whether its run took it.
                        if (inbox.claims(id).isNotEmpty()) harness.store.entries(agent, id).let { delivery.withLock { inbox.reconcile(id, it); publishQueue(agent, id) } }
                        if (!ready(id)) return@withLock false
                        admission.withLock {
                            val next = delivery.withLock { inbox.take(id)?.also { publishQueue(agent, id) } } ?: return@withLock false
                            val message = next.message
                            try { external.send(message.params.copy(delivery = SendDelivery.Turn, submissionId = message.id), null,
                                kind = Runs.Kind.entries.firstOrNull { it.name == message.kind } ?: Runs.Kind.User, commit = { result, write ->
                                    val attempt = external.record(id).generation
                                    delivery.withLock { inbox.ack(id, message.id) { ack ->
                                        receipts.settle(harness.database, id, message.id, SubmissionConsumption(result.runId.value, attempt, SubmissionOutcome.Consumed)) { write(); ack() }
                                    } }
                                }) }
                            catch (e: CancellationException) {
                                withContext(NonCancellable) { delivery.withLock { inbox.unclaim(id, message.id); publishQueue(agent, id) } }
                                currentCoroutineContext().ensureActive()
                                // An observer vetoed the run, e.g. a stopped parent: try again later, not right away.
                                throw VetoedRun(e)
                            }
                            catch (e: Exception) {
                                settle(agent, id, message.id, e)
                                return@withLock external.isActive(id) || inbox.queued(id).firstOrNull()?.message?.id != message.id
                            }
                            settle(agent, id, message.id, null)
                            true
                        }
                    } } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        if (inbox.closed(id)) break
                        if (backoff.failed(veto = e is VetoedRun)) {
                            logger.error(e) { "Queued delivery in Session $id keeps failing; retrying every ${retry.slow}ms" }
                            agent?.let { a -> try { harness.log.deliveryStalled(a, id, e) } catch (n: Exception) { logger.warn(n) { "Stalled delivery notice not saved" } } }
                        }
                        logger.warn { "Queued delivery failed in Session $id; retrying in ${backoff.delay}ms: ${e.message}" }
                        continue
                    }
                    if (backoff.reset()) logger.info { "Queued delivery in Session $id recovered" }
                    if (!more) break
                }
            } finally {
                withContext(NonCancellable) {
                    delivery.withLock {
                        pumping.remove(id)
                        if (!closing && (inbox.hasWake(id) || inbox.claims(id).isNotEmpty() || (!inbox.paused(id) && inbox.hasQueued(id) && ready(id)))) pump(agent, id)
                    }
                }
            }
        }
    }

    init {
        native.takeRetryWakes = { subAgents?.takeRetryWakes(it).orEmpty() }
    }

    suspend fun join(id: SessionId) = if (external.owns(id)) external.join(id) else runs.join(id)

    internal suspend fun createChild(agent: AgentId, parent: SessionParent, settings: SessionSettings?): SessionInfo {
        val ceiling = log.storedSettings(parent.agentId, parent.sessionId).policyCeiling
        require(ceiling == null || registry.registration(agent) == null) { "This child harness cannot enforce the inherited Policy ceiling" }
        return if (registry.registration(agent) != null) management.withLock { external.create(agent, parent) }
        else log.createChild(agent, parent, ceiling?.let { (settings ?: SessionSettings()).copy(policyCeiling = it) } ?: settings, hidden = settings != null)
    }

    internal suspend fun trySteer(params: SendParams, allowed: suspend () -> Boolean, fallback: suspend () -> Unit): Boolean =
        !external.owns(requireNotNull(params.sessionId)) && native.trySteer(params, allowed, fallback)

    internal suspend fun report(agent: AgentId, id: SessionId, take: suspend () -> SubAgentWake?, restore: suspend (SubAgentWake, Exception?) -> Boolean) {
        if (!external.owns(id)) native.report(agent, id, take, restore)
        else delivery.withLock {
            inbox.offerWake(agent, id, ExternalWake(take, restore))
            pump(agent, id)
        }
    }

    private suspend fun forAgent(agentId: AgentId): ExecutionDispatch = if (registry.registration(agentId) != null) external else native

    private suspend fun forSession(sessionId: SessionId): ExecutionDispatch = if (external.owns(sessionId)) external else native

    context(_: Raise<AgentError>)
    suspend fun open(agentId: AgentId, claim: (suspend (SessionInfo) -> Unit)? = null): SessionInfo =
        if (registry.registration(agentId) != null) management.withLock { external.create(agentId, null, claim) } else native.open(agentId, claim)

    override suspend fun create(agentId: AgentId): SessionInfo = throwing<AgentError, _> { open(agentId) }

    override suspend fun snapshot(agentId: AgentId, sessionId: SessionId) = forAgent(agentId).snapshot(agentId, sessionId)

    context(_: Raise<SessionError>, _: Raise<AgentError>)
    suspend fun snapshot(sessionId: SessionId): ExecutionSnapshot =
        if (external.owns(sessionId)) external.snapshot(sessionId) else native.snapshotOf(native.owner(sessionId) ?: raise(SessionError.Unknown), sessionId)

    /** Every answer, from any client, is staged in its run's interaction set and released with the rest of it. */
    override suspend fun answer(answer: RespondParams): Boolean {
        val target = subAgents?.target(answer)?.takeIf { child -> log.pending(child.sessionId).any { it.id == child.requestId } } ?: answer
        log.pending(target.sessionId).firstOrNull { it.id == target.requestId }?.let { harness.checkAnswer(it, target.answer, external.owns(target.sessionId)) }
        val parked = if (external.owns(target.sessionId)) external.isActive(target.sessionId) else runs.isActive(target.sessionId)
        return harness.interactions.respond(target, parked, ::release)
    }

    context(_: Raise<SessionError>)
    suspend fun answerBatch(params: RespondBatchParams, management: Boolean, deviceId: String?) {
        val answers = params.answers.map { RespondParams(params.sessionId, it.requestId, it.answer, deviceId) }
        val settled = harness.interactions.respondBatch(params.sessionId, answers, { open ->
            for (answer in answers) {
                val pending = open.single { it.id == answer.requestId }
                if (!management && (answer.answer is InteractionAnswer.Approval || pending is PendingInteraction.Approval || pending is PendingInteraction.HarnessApproval))
                    raise(SessionError.ManagementRequired)
                val external = external.owns(params.sessionId)
                harness.checkAnswer(pending, answer.answer, external)
                if (external) this.external.validateAnswer(answer)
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
        return withContext(NonCancellable) { forSession(answer.sessionId).answer(answer).also { if (it) record() } }
    }

    override suspend fun send(params: SendParams): SendResult = throwing<ServerError, _> { send(params, null) }

    internal suspend fun sendChild(params: SendParams): SendResult =
        throwing<ServerError, _> { send(params, null, Runs.Kind.Child) }

    /** [catalogs] are the Surface catalogs of the client sending, for the built-in harness. */
    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun send(params: SendParams, catalogs: List<UiCatalog>?, kind: Runs.Kind = Runs.Kind.User, onEvent: suspend (AgentEvent) -> Unit = {}): SendResult {
        val session = params.sessionId
        val action = params.action
        if (session != null && action != null && workflowSurface(params.agentId, session, action))
            return SendResult(session, RunId(Uuid.random().toString()), params.text)
        if (registry.registration(params.agentId) == null) return native.send(params, catalogs, kind, onEvent)
        return management.withLock {
            receipts.get(params)?.let { receipt ->
                require(external.owns(requireNotNull(session)) && external.sessionAgent(session) == params.agentId) { "Session does not belong to this Agent" }
                if (!receipts.matches(receipt, params)) raise(SessionError.Conflict("Submission identity reused with different content"))
                return@withLock receipts.result(receipt, params)
            }
            if (params.requireNoInterrupts && session != null && harness.interactions.open(session))
                raise(SessionError.Conflict("Answer the open interrupts with resume"))
            val turn = params.copy(delivery = if (params.delivery == SendDelivery.QueueIfBusy) SendDelivery.Turn else params.delivery)
            if (session == null && params.delivery != SendDelivery.Queue) return@withLock external.send(turn, null, kind = kind, commit = { result, write -> receipts.admit(harness.database, params, result, write) })
            val id = session ?: external.create(params.agentId).id
            require(external.owns(id) && external.sessionAgent(id) == params.agentId) { "Session does not belong to this Agent" }
            val submission = params.submissionId?.let { submission ->
                val used = submission in external.record(id).submissions ||
                    delivery.withLock { (inbox.queued(id) + inbox.claims(id)).any { it.message.id == submission } }
                if (used) Uuid.random().toString() else submission
            }
            val queued = params.delivery == SendDelivery.Queue || params.delivery == SendDelivery.QueueIfBusy &&
                (external.isActive(id) || harness.interactions.open(id))
            suspend fun enqueue(): SendResult {
                val message = QueuedMessage(submission ?: Uuid.random().toString(), params.text)
                delivery.withLock {
                    inbox.enqueue(params.agentId, id, Queued(InboxMessage(message.id, params.copy(sessionId = id, submissionId = message.id), kind.name), message, Unit), commit = { write ->
                        receipts.admit(harness.database, params, SendResult(id, RunId(message.id), params.text, queued = true), write)
                    })
                    publishQueue(params.agentId, id)
                    pump(params.agentId, id)
                }
                return SendResult(id, RunId(message.id), params.text, queued = true)
            }
            val result = if (queued) enqueue() else {
                delivery.withLock { inbox.resume(id) }
                try { external.send(turn.copy(sessionId = id, submissionId = submission), null, kind = kind, commit = { result, write -> receipts.admit(harness.database, params, result, write) }) }
                catch (e: Runs.Busy) {
                    if (params.delivery != SendDelivery.QueueIfBusy) throw e
                    enqueue()
                }
            }
            result
        }
    }

    suspend fun cancelQueued(params: CancelQueuedParams) {
        if (!external.owns(params.sessionId)) return native.cancelQueued(params)
        require(external.sessionAgent(params.sessionId) == params.agentId) { "Session does not belong to this Agent" }
        delivery.withLock {
            if (inbox.cancel(params.sessionId, params.id) { write ->
                receipts.settle(harness.database, params.sessionId, params.id, SubmissionConsumption(null, null, SubmissionOutcome.Cancelled), write)
            } && !closing) pump(params.agentId, params.sessionId)
            publishQueue(params.agentId, params.sessionId)
        }
    }

    override suspend fun stop(sessionId: SessionId) {
        val active = if (external.owns(sessionId)) external.isActive(sessionId) else runs.isActive(sessionId)
        if (active) harness.interactions.stop(sessionId)
        if (external.owns(sessionId)) {
            admission.withLock { delivery.withLock { try { inbox.pauseForStop(sessionId) } finally { inbox.settleWake(sessionId) } } }
            subAgents?.cancelChildren(sessionId)
            external.stop(sessionId)
        } else {
            subAgents?.markStopped(sessionId)
            native.stop(sessionId)
            subAgents?.cancelChildren(sessionId)
        }
    }

    internal suspend fun delete(agent: AgentId, id: SessionId) {
        subAgents?.cancelChildren(id, deletingSession = true)
        delivery.withLock { inbox.forget(agent, id) }
        native.forget(agent, id)
        receipts.delete(id)
        if (external.owns(id)) management.withLock {
            try { withTimeoutOrNull(1_000) { external.stop(id) } }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Discard the connection even if the harness rejected cancellation. */ }
            external.delete(agent, id)
        } else {
            native.stop(id)
            runs.join(id)
        }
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
)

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
