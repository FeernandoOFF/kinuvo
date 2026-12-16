package kinuvo.server.execution

import kinuvo.protocol.agent.AgentError
import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.server.ServerError
import kinuvo.server.throwing
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.harness.Agent
import kinuvo.harness.ExecutionDispatch
import kinuvo.harness.ExecutionInput
import kinuvo.harness.RunKind
import kinuvo.harness.admission
import kinuvo.harness.ToolReports
import kinuvo.server.AgentRuntime
import kinuvo.server.Runs
import kinuvo.server.SubAgentWake
import kinuvo.server.storage.SubmissionConsumption
import kinuvo.server.storage.SubmissionOutcome
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
    journal: InboxJournal,
) : ExecutionDispatch {
    /** [params] is what a client sent, for the journal; null for runs the Server starts itself. */
    private data class Pending(val agent: Agent, val session: SessionId, val input: ExecutionInput, val message: QueuedMessage, val onEvent: suspend (AgentEvent) -> Unit, val kind: Runs.Kind, val unsteered: (suspend () -> Unit)? = null, val params: SendParams? = null)
    private val deliveryLock = Mutex()
    private val receipts = harness.submissionReceipts
    private class ChildReport(val agent: Agent, val take: suspend () -> SubAgentWake?, val restore: suspend (SubAgentWake, Exception?) -> Boolean)
    private val inbox = RunInbox<Pending, ChildReport>(journal)
    internal var takeRetryWakes: suspend (SessionId) -> List<SubAgentWake> = { emptyList() }
    /** Each running pump's retry state, so a new trigger can cut its wait short. */
    private val pumping = mutableMapOf<SessionId, Backoff>()
    /** Sessions whose next queued message waits for its model or attachments to be ready; see [retry]. */
    private val blocked = mutableSetOf<SessionId>()
    /** Set as the Server shuts down, so no queued message starts a run that would only be cut short. */
    @Volatile private var closing = false
    internal var retry = DeliveryRetry()

    fun close() { closing = true }

    private inline fun logged(what: String, session: SessionId, block: () -> Unit) =
        try { block() } catch (e: Exception) { log.error(e) { "Inbox of Session $session could not $what" } }

    /**
     * Settles claimed message [id] once its run is done: acked if the log shows the run took it, put back if the run was
     * stopped first (a Stop's pause or shutdown keeps it from running again), and otherwise recorded as failed, then acked.
     */
    private suspend fun settle(agent: AgentId, session: SessionId, id: String, stopped: Boolean, error: String?) {
        if (inbox.claims(session).none { it.message.id == id }) return
        when {
            admitted(harness.store.entries(agent, session), id) -> inbox.ack(session, id)
            stopped -> inbox.unclaim(session, id) { it.retried() }
            else -> fail(agent, session, id, error ?: "Its run ended before taking it", published = error != null)
        }
    }

    private suspend fun fail(agent: AgentId, session: SessionId, id: String, reason: String, published: Boolean = false) {
        harness.log.queuedFailed(agent, session, id, reason, published) { write ->
            inbox.ack(session, id) { ack ->
                receipts.settle(harness.database, session, id, SubmissionConsumption(null, null, SubmissionOutcome.Failed, reason)) { write(); ack() }
            }
        }
    }

    /** [this] as a new attempt: its own run, logged under the message's id so the log shows whether it took it. */
    private fun Pending.retried() = copy(input = input.copy(runId = RunId(Uuid.random().toString()), submissionId = input.submissionId ?: message.id))

    private fun Pending.queued() = Queued(InboxMessage(message.id, requireNotNull(params), kind.name), message, this)

    private suspend fun publishQueue(agent: AgentId, session: SessionId) {
        harness.log.publish(agent, session, AgentEvent.QueueChanged(inbox.queued(session).map { it.display }))
    }

    suspend fun cancelQueued(p: CancelQueuedParams) = delivering {
        require(owner(p.sessionId) == p.agentId) { "Session does not belong to this Agent" }
        if (inbox.cancel(p.sessionId, p.id) { write ->
            receipts.settle(harness.database, p.sessionId, p.id, SubmissionConsumption(null, null, SubmissionOutcome.Cancelled), write)
        }) {
            blocked -= p.sessionId
            pump(p.sessionId)
        }
        publishQueue(p.agentId, p.sessionId)
    }

    /** Restores what [record] journalled before the Server stopped, settled against [entries], and delivers it. */
    internal suspend fun recover(record: InboxRecord, entries: List<SessionEntry>) {
        restore(record, entries)
        deliverRestored(record)
    }

    /** Restores [record] settled against [entries], without delivering it yet. */
    internal suspend fun restore(record: InboxRecord, entries: List<SessionEntry>) = deliveryLock.withLock {
        inbox.restore(record)
        inbox.reconcile(record.sessionId, entries)
    }

    internal suspend fun deliverRestored(record: InboxRecord) = deliveryLock.withLock {
        publishQueue(record.agentId, record.sessionId)
        pump(record.sessionId)
    }

    /** Delivers again to Sessions whose queued message waited for readiness. */
    internal suspend fun retry() = delivering { blocked.toList().also { blocked.clear() }.forEach(::pump) }

    internal suspend fun owe(agent: AgentId, sessionId: SessionId, children: Collection<String>) = inbox.owe(agent, sessionId, children)

    internal fun owed(sessionId: SessionId) = inbox.owed(sessionId)

    internal suspend fun delivered(sessionId: SessionId, children: Collection<String>) = inbox.delivered(sessionId, children)

    internal suspend fun forget(agent: AgentId, sessionId: SessionId) = delivering {
        blocked -= sessionId
        receipts.delete(sessionId)
        inbox.forget(agent, sessionId)
    }

    internal fun quarantine(sessionId: SessionId) = inbox.quarantine(sessionId)

    /** Prepares claimed [next], journalled before a restart, as a run of its own logged under the message's id. */
    private suspend fun restored(next: Queued<Pending>): Pending = next.payload ?: throwing<ServerError, _> {
        prepare(next.message.params.copy(delivery = SendDelivery.Queue), null, {}, Runs.Kind.entries.firstOrNull { it.name == next.message.kind } ?: Runs.Kind.User, null,
            RunId(Uuid.random().toString()), submission = next.message.id).first
    }

    private fun pump(session: SessionId) {
        pumping[session]?.let { it.kick(); return }
        val backoff = Backoff(retry).also { pumping[session] = it }
        scope.launch {
            try {
                while (true) {
                    runs.join(session)
                    harness.interactions.awaitClear(session)
                    backoff.await()
                    val started = try { deliveryLock.withLock {
                        if (closing) return@withLock false
                        if (runs.isActive(session) || harness.interactions.open(session)) return@withLock true
                        inbox.takeWake(session)?.let { pending ->
                            inbox.settleWake(session)
                            val wake = pending.take()
                            if (wake != null) {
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
                        // A claim left by a failed settle: its run is over, so the log tells whether it took it.
                        if (inbox.claims(session).isNotEmpty()) inbox.agent(session)?.let { inbox.reconcile(session, harness.store.entries(it, session)) { p -> p.retried() } }
                        val next = inbox.take(session) ?: return@withLock false
                        val id = next.message.id
                        val agent = next.message.params.agentId
                        publishQueue(agent, session)
                        try { start(restored(next)) }
                        catch (e: CancellationException) {
                            withContext(NonCancellable) { logged("put back $id", session) { inbox.unclaim(session, id) { it.retried() } } }
                            currentCoroutineContext().ensureActive()
                            // An observer vetoed the run, e.g. a stopped parent: try again later, not right away.
                            throw VetoedRun(e)
                        }
                        catch (e: InputNotReady) {
                            inbox.unclaim(session, id)
                            blocked += session
                            publishQueue(agent, session)
                            log.info { "Queued message $id waits for readiness in Session $session: ${e.message}" }
                            return@withLock false
                        }
                        // Stopped while it was set up: its run's end put it back already.
                        catch (_: Runs.StoppedBeforeStart) { return@withLock false }
                        catch (e: Exception) {
                            if (inbox.claims(session).any { it.message.id == id }) {
                                fail(agent, session, id, e.message ?: "Queued message failed")
                            }
                        }
                        true
                    } } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        // E.g. its journal couldn't be written: the message stays queued, so try again a little later.
                        if (inbox.closed(session)) break
                        if (backoff.failed(veto = e is VetoedRun)) {
                            log.error(e) { "Queued delivery in Session $session keeps failing; retrying every ${retry.slow}ms" }
                            inbox.agent(session)?.let { a -> try { harness.log.deliveryStalled(a, session, e) } catch (n: Exception) { log.warn(n) { "Stalled delivery notice not saved" } } }
                        }
                        log.warn { "Queued delivery failed in Session $session; retrying in ${backoff.delay}ms: ${e.message}" }
                        continue
                    }
                    if (backoff.reset()) log.info { "Queued delivery in Session $session recovered" }
                    if (!started) break
                }
            } finally {
                withContext(NonCancellable) {
                    deliveryLock.withLock {
                        pumping.remove(session)
                        if (!closing && (inbox.hasWake(session) || inbox.claims(session).isNotEmpty() || (!inbox.paused(session) && session !in blocked && inbox.hasQueued(session)))) pump(session)
                    }
                }
            }
        }
    }

    /** Marks a coroutine that holds [deliveryLock] while it starts a run. */
    private object Delivering : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<Delivering>
    }

    /**
     * [block] under [deliveryLock], unless this coroutine holds it already: a run stopped while set up ends inside [start],
     * where its observers may stop, wake or forget Sessions (SubAgents' cancelChildren stops the children).
     */
    private suspend fun <T> delivering(block: suspend () -> T): T =
        if (currentCoroutineContext()[Delivering.Key] != null) block() else deliveryLock.withLock { block() }

    /** Starts [p]; callers hold [deliveryLock]. */
    private suspend fun start(p: Pending, wake: SubAgentWake? = null, commit: suspend (suspend () -> Unit) -> Unit = { it() }): Runs.Run {
        if (runs.isActive(p.session)) throw Runs.Busy()
        inbox.openSteering(p.agent.id, p.session)
        var startingWake = wake
        val claim = inbox.claims(p.session).firstOrNull { it.message.id == p.message.id }
        try {
            return withContext(Delivering) { runs.start(p.agent, p.session, p.input.copy(steering = {
                deliveryLock.withLock {
                    inbox.drainSteering(p.session).map { pending ->
                        val kind = pending.input.kind as RunKind.Chat
                        SessionEntry.UserMessage(pending.input.text, null, kind.attachments, kind.voice, submissionId = pending.input.submissionId ?: pending.message.id, action = pending.input.action, inputs = pending.input.inputs)
                    } + buildList<SessionEntry> {
                        startingWake?.let { add(it.report) }
                        startingWake = null
                        if (p.kind == Runs.Kind.User) takeRetryWakes(p.session).forEach { add(it.report) }
                        inbox.takeWake(p.session)?.also { inbox.settleWake(p.session) }?.take?.invoke()?.let { add(it.report) }
                    }
                }
            }), kind = p.kind, commit = { write ->
                if (claim == null) commit(write) else inbox.ack(p.session, p.message.id) { ack ->
                    val run = requireNotNull(p.input.runId).value
                    receipts.settle(harness.database, p.session, p.message.id, SubmissionConsumption(run, run, SubmissionOutcome.Consumed)) { write(); ack() }
                }
            }, reserved = {
                wake?.let { harness.log.appendAll(p.agent.id, p.session, listOf(it.saved)) }
            }, onEvent = p.onEvent, onDone = { stopped ->
                val reported = if (inbox.owed(p.session).isEmpty()) emptySet() else reportedChildren(harness.store.entries(p.agent.id, p.session))
                val error = (harness.log.completion(p.session) as? AgentEvent.RunError)?.message
                delivering {
                    // Each step is logged on failure rather than skipping the rest; what stays claimed is settled at boot.
                    try { settle(p.agent.id, p.session, p.message.id, stopped, error) }
                    catch (e: Exception) { log.error(e) { "Queued message ${p.message.id} stays claimed in Session ${p.session}" } }
                    logged("forget reported results", p.session) { inbox.delivered(p.session, reported) }
                    val remaining = inbox.closeSteering(p.session)
                    logged("requeue steering", p.session) { inbox.requeue(p.agent.id, p.session, remaining.filter { it.unsteered == null }.map { it.retried().queued() }) }
                    if (!stopped) remaining.mapNotNull { it.unsteered }.forEach { fallback ->
                        scope.launch {
                            try { fallback() }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { log.warn(e) { "Sub-agent follow-up could not queue in Session ${p.session}" } }
                        }
                    }
                    if (stopped) {
                        logged("pause", p.session) { inbox.pause(p.agent.id, p.session) }
                        inbox.settleWake(p.session)
                    }
                    publishQueue(p.agent.id, p.session)
                    pump(p.session)
                }
                // Cancellation unwinds without a terminal event of its own, so a stale `running` flag or pending
                // interaction (e.g. an mcp_login Connect) would otherwise outlive the run that was holding it.
                if (stopped) harness.log.clearIfStopped(p.agent.id, p.session)
                ran(p.agent, p.session)
            }, onInterrupted = { runId ->
                // Shutdown stopped it before its prompt reached the model: its claim is delivered again after a restart.
                if (claim != null) {
                    val entries = harness.store.entries(p.agent.id, p.session)
                    val at = entries.indexOfFirst { it is SessionEntry.RunStarted && it.runId == runId.value }
                    // Only this attempt's admission, logged right after its start; what others wrote meanwhile stays.
                    val admitted = p.input.admission()
                    val positions = if (at < 0) emptySet() else admitted.indices.filter { entries.getOrNull(at + 1 + it)?.withWrittenAt(null) == admitted[it] }.map { at + 1 + it }.toSet()
                    harness.log.discard(p.agent.id, p.session, positions) { discard ->
                        inbox.requeue(p.agent.id, p.session, listOf(Queued(claim.message, claim.display, p.retried()))) { requeue ->
                            receipts.settle(harness.database, p.session, p.message.id, null) { discard(); requeue() }
                        }
                    }
                }
            }) }
        } catch (e: Exception) { inbox.closeSteering(p.session); throw e }
    }

    context(_: Raise<AgentError>)
    suspend fun open(agentId: AgentId, claim: (suspend (SessionInfo) -> Unit)? = null): SessionInfo = harness.newSession(agent(agentId), claim = claim)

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
        // Outside the lock: the ended run's cleanup takes it.
        if (p.delivery == SendDelivery.Turn && unsteered == null) p.sessionId?.let { runs.awaitEnded(it) }
        return deliveryLock.withLock {
            receipts.get(p)?.let { receipt ->
                if (!receipts.matches(receipt, p)) raise(SessionError.Conflict("Submission identity reused with different content"))
                val agent = agent(p.agentId)
                if (harness.store.sessions(agent.id).none { it.id == p.sessionId }) raise(SessionError.NotOfAgent(requireNotNull(p.sessionId), agent.id))
                val activation = if (ServerFeature.Skills in capabilities().features) harness.slashActivation(agent, p.text) else null
                return@withLock receipts.result(receipt, p).copy(message = activation?.second ?: p.text, activation = activation?.first)
            }
            if (p.requireNoInterrupts && p.sessionId?.let { harness.interactions.open(it) } == true)
                raise(SessionError.Conflict("Answer the open interrupts with resume"))
            val submission = p.submissionId?.let { id ->
                val session = p.sessionId
                val used = session != null && ((inbox.queued(session) + inbox.claims(session)).any { it.message.id == id } ||
                    harness.store.entries(p.agentId, session).any { it is SessionEntry.UserMessage && it.submissionId == id })
                if (used) Uuid.random().toString() else id
            }
            val (pending, activation) = prepare(p, requested, onEvent, runKind, unsteered, RunId(submission ?: Uuid.random().toString()), submission)
            val sessionId = pending.session
            val agent = pending.agent
            if (unsteered != null && (inbox.paused(sessionId) || !inbox.steerable(sessionId) || !runs.isActive(sessionId) || !steerAllowed())) return@withLock null
            var queued = p.delivery == SendDelivery.Queue ||
                p.delivery == SendDelivery.QueueIfBusy && (runs.isActive(sessionId) || harness.interactions.open(sessionId)) ||
                p.delivery == SendDelivery.Turn && harness.interactions.open(sessionId)
            suspend fun enqueue() {
                blocked -= sessionId
                inbox.enqueue(agent.id, sessionId, pending.queued(), commit = { write ->
                    receipts.admit(harness.database, p, SendResult(sessionId, requireNotNull(pending.input.runId), pending.message.text, activation, queued = true), write)
                })
                publishQueue(agent.id, sessionId)
                pump(sessionId)
            }
            val steering = p.delivery == SendDelivery.Steer && runs.isActive(sessionId)
            when {
                steering -> {
                    check(inbox.steerable(sessionId)) { "This run cannot take steering input" }
                    require(activation == null) { "Skill commands cannot steer a running turn" }
                    harness.log.updateDetails(agent.id, sessionId, settled = false)
                    inbox.steer(sessionId, pending)
                }
                queued -> enqueue()
                else -> {
                    inbox.resume(sessionId)
                    blocked -= sessionId
                    try { start(pending, commit = { write ->
                        receipts.admit(harness.database, p, SendResult(sessionId, requireNotNull(pending.input.runId), pending.message.text, activation), write)
                    }) }
                    catch (e: Runs.Busy) {
                        if (p.delivery != SendDelivery.QueueIfBusy) throw e
                        queued = true
                        enqueue()
                    }
                }
            }
            SendResult(sessionId, requireNotNull(pending.input.runId), pending.message.text, activation, queued).also { result ->
                if (steering) withContext(NonCancellable) { receipts.put(p, result) }
            }
        }
    }

    /** Checks and stages what [p] sends, as the run it would start under [id]. */
    context(_: Raise<AgentError>, _: Raise<SessionError>)
    private suspend fun prepare(p: SendParams, requested: List<UiCatalog>?, onEvent: suspend (AgentEvent) -> Unit, runKind: Runs.Kind, unsteered: (suspend () -> Unit)?, id: RunId, submission: String? = null): Pair<Pending, SessionEntry.Activation?> {
        val catalogs = requested ?: harness.uiCatalogs.forRun()
        val agent = agent(p.agentId)
        require(p.text.isNotBlank() || p.attachments.isNotEmpty()) { "Add a message or attachment" }
        check(p.attachments.isEmpty() || ServerFeature.Attachments in capabilities().features) { "Attachments are not available on this Server" }
        require(p.attachments.size <= MAX_ATTACHMENTS && p.attachments.distinct().size == p.attachments.size) { "Attach up to 4 different files" }
        val uploaded = withContext(harness.sources.dispatchers.default) { p.attachments.map(harness.attachments::get) }
        require(uploaded.sumOf { it.size } <= MAX_ATTACHMENT_TOTAL_BYTES) { "Attachments must total 20 MB or less" }
        val sessionId = p.sessionId?.also { id ->
            if (harness.store.sessions(agent.id).none { it.id == id }) raise(SessionError.NotOfAgent(id, agent.id))
        } ?: harness.newSession(agent).id
        val effective = harness.composer.capabilities(agent, sessionId, null, capabilities())
        try {
            effective.chat.requireReady()
            uploaded.forEach { attachment -> effective.attachment(attachment.mimeType).requireReady() }
        } catch (e: IllegalStateException) { throw InputNotReady(e.message) }
        val attachments = stageLargeText(agent, uploaded, effective.stagesLargeText)
        val (activation, message) = (if (ServerFeature.Skills in capabilities().features) harness.slashActivation(agent, p.text) else null) ?: (null to p.text)
        val kind = RunKind.Chat(activation, attachments, p.voice, discovery = p.discovery && !p.voice && p.action == null && p.delivery == SendDelivery.Turn, catalogs = catalogs, reports = toolReports(agent, sessionId, catalogs))
        val pending = Pending(agent, sessionId, ExecutionInput(message, action = p.action, kind = kind, runId = id, submissionId = submission ?: id.value.takeIf { p.delivery == SendDelivery.Queue }), QueuedMessage(submission ?: id.value, message, attachments), onEvent, runKind, unsteered,
            params = p.takeIf { unsteered == null }?.copy(sessionId = sessionId))
        return pending to activation
    }

    private suspend fun stageLargeText(agent: Agent, list: List<Attachment>, allowed: Boolean): List<Attachment> = list.map { a ->
        if (attachmentInput(a.mimeType) != "text" || a.size <= MAX_TEXT_ATTACHMENT_BYTES) a else {
            val stager = harness.attachmentStager?.takeIf { allowed } ?: throw IllegalArgumentException(LARGE_TEXT_NEEDS_EXEC)
            val bytes = withContext(harness.sources.dispatchers.default) { harness.attachments.bytes(a) }
            a.copy(path = requireNotNull(stager.stage(agent, "${a.id}-${a.name}", bytes)) { LARGE_TEXT_NEEDS_EXEC })
        }
    }

    internal suspend fun report(agentId: AgentId, sessionId: SessionId, take: suspend () -> SubAgentWake?, restore: suspend (SubAgentWake, Exception?) -> Boolean) {
        val agent = throwing<AgentError, _> { agent(agentId) }
        delivering {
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
        delivering {
            try { inbox.pauseForStop(sessionId) } finally {
                inbox.settleWake(sessionId)
                runs.stop(sessionId)
            }
        }
    }
}

/** Pauses [session] for a Stop, durably if its journal can be written and otherwise only until a restart. */
internal suspend fun RunInbox<*, *>.pauseForStop(session: SessionId) =
    try { pause(null, session, durable = true) }
    catch (e: Exception) { log.error(e) { "Stop's pause of Session $session isn't journalled" }; pause(null, session) }

/** The model or an attachment's input isn't ready yet, e.g. its provider is still signing in. */
class InputNotReady(message: String?) : IllegalStateException(message)

internal const val LARGE_TEXT_NEEDS_EXEC = "Large text files need an agent with exec and a model that can use tools (max 256 KB otherwise)"
