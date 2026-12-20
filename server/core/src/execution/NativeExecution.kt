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
import kinuvo.server.storage.SubmissionReceipt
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
import kotlin.concurrent.Volatile
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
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
) : ExecutionDispatch {
    private val receipts = harness.submissionReceipts
    private val path = SendPath(harness, runs)
    internal var takeRetryWakes: suspend (SessionId) -> List<SubAgentWake> = { emptyList() }
    /** Set as the Server shuts down, so no queued message starts a run that would only be cut short. */
    @Volatile private var closing = false
    internal var retry = DeliveryRetry()

    fun close() { closing = true }

    private fun inbox(session: SessionId) = runs.runner(session).inbox

    private fun blocked(session: SessionId, value: Boolean) { runs.runner(session).blocked = value }

    private inline fun logged(what: String, session: SessionId, block: () -> Unit) =
        try { block() } catch (e: Exception) { log.error(e) { "Inbox of Session $session could not $what" } }

    /**
     * Settles claimed message [id] once its run is done: acked if the log shows the run took it, put back if the run was
     * stopped first (a Stop's pause or shutdown keeps it from running again), and otherwise recorded as failed, then acked.
     */
    private suspend fun settle(agent: AgentId, session: SessionId, id: String, stopped: Boolean, error: String?) {
        if (inbox(session).claims(session).none { it.message.id == id }) return
        when {
            admitted(harness.store.entries(agent, session), id) -> inbox(session).ack(session, id)
            stopped -> inbox(session).unclaim(session, id) { it.retried() }
            else -> fail(agent, session, id, error ?: "Its run ended before taking it", published = error != null)
        }
    }

    private suspend fun fail(agent: AgentId, session: SessionId, id: String, reason: String, published: Boolean = false) {
        harness.log.queuedFailed(agent, session, id, reason, published) { write ->
            inbox(session).ack(session, id) { ack ->
                receipts.settle(harness.database, session, id, SubmissionConsumption(null, null, SubmissionOutcome.Failed, reason)) { write(); ack() }
            }
        }
    }

    /** [this] as a new attempt: its own run, logged under the message's id so the log shows whether it took it. */
    private fun Pending.retried() = copy(input = input.copy(runId = RunId(Uuid.random().toString()), submissionId = input.submissionId ?: message.id))

    private fun Pending.queued() = Queued(InboxMessage(message.id, requireNotNull(params), kind.name), message, this)

    private suspend fun publishQueue(agent: AgentId, session: SessionId) {
        harness.log.publish(agent, session, AgentEvent.QueueChanged(inbox(session).queued(session).map { it.display }))
    }

    suspend fun cancelQueued(p: CancelQueuedParams) = delivering(p.sessionId) {
        require(owner(p.sessionId) == p.agentId) { "Session does not belong to this Agent" }
        if (inbox(p.sessionId).cancel(p.sessionId, p.id) { write ->
            receipts.settle(harness.database, p.sessionId, p.id, SubmissionConsumption(null, null, SubmissionOutcome.Cancelled), write)
        }) {
            blocked(p.sessionId, false)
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
    internal suspend fun restore(record: InboxRecord, entries: List<SessionEntry>) = runs.runner(record.sessionId).exclusive {
        inbox(record.sessionId).restore(record)
        inbox(record.sessionId).reconcile(record.sessionId, entries)
    }

    internal suspend fun deliverRestored(record: InboxRecord) = runs.runner(record.sessionId).exclusive {
        publishQueue(record.agentId, record.sessionId)
        pump(record.sessionId)
    }

    /** Delivers again to Sessions whose queued message waited for readiness. */
    internal fun retry() = runs.unblock().forEach(::pump)

    internal suspend fun owe(agent: AgentId, sessionId: SessionId, children: Collection<String>) { runs.runnerUnlessDeleted(sessionId)?.inbox?.owe(agent, sessionId, children) }

    internal fun owed(sessionId: SessionId) = runs.runnerUnlessDeleted(sessionId)?.inbox?.owed(sessionId).orEmpty()

    internal suspend fun delivered(sessionId: SessionId, children: Collection<String>) { runs.runnerUnlessDeleted(sessionId)?.inbox?.delivered(sessionId, children) }

    internal suspend fun forget(agent: AgentId, sessionId: SessionId) = delivering(sessionId) {
        blocked(sessionId, false)
        receipts.delete(sessionId)
        inbox(sessionId).forget(agent, sessionId)
        runs.delete(sessionId)
    }

    internal fun quarantine(sessionId: SessionId) = inbox(sessionId).quarantine(sessionId)

    /** Prepares claimed [next], journalled before a restart, as a run of its own logged under the message's id. */
    private suspend fun restored(next: Queued<Pending>): Pending = next.payload ?: throwing<ServerError, _> {
        prepare(next.message.params.copy(delivery = SendDelivery.Queue), null, {}, Runs.Kind.entries.firstOrNull { it.name == next.message.kind } ?: Runs.Kind.User, null,
            RunId(Uuid.random().toString()), submission = next.message.id).first
    }

    private fun pump(session: SessionId) = runs.runner(session).pump(delivery)

    private val delivery = object : Delivery {
        override val closing get() = this@NativeExecution.closing || runs.isShut
        override val retry get() = this@NativeExecution.retry
        override suspend fun ready(session: SessionId) = harness.interactions.awaitClear(session)
        override fun closed(session: SessionId) = runs.isDeleted(session) || inbox(session).closed(session)
        override fun pending(session: SessionId) = !runs.isDeleted(session) && (inbox(session).hasWake(session) ||
            inbox(session).claims(session).isNotEmpty() || (!inbox(session).paused(session) && !runs.runner(session).blocked && inbox(session).hasQueued(session)))

        override suspend fun stalled(session: SessionId, error: Exception) {
            if (runs.isDeleted(session)) return
            inbox(session).agent(session)?.let { a -> try { harness.log.deliveryStalled(a, session, error) } catch (n: Exception) { log.warn(n) { "Stalled delivery notice not saved" } } }
        }

        override suspend fun step(session: SessionId): Boolean {
            if (runs.isDeleted(session)) return false
            if (runs.isActive(session) || harness.interactions.open(session)) return true
            val stops = runs.runner(session).stops
            inbox(session).takeWake(session)?.let { pending ->
                inbox(session).settleWake(session)
                val wake = pending.take()
                if (wake != null) {
                    val runId = RunId(Uuid.random().toString())
                    suspend fun restore(error: Exception?): Boolean {
                        inbox(session).owe(pending.agent.id, session, wake.children)
                        return pending.restore(wake, error)
                    }
                    suspend fun failed(error: Exception) {
                        if (restore(error)) {
                            harness.log.publish(pending.agent.id, session, AgentEvent.RunStarted(runId))
                            harness.log.publish(pending.agent.id, session, AgentEvent.RunError(runId, error.message ?: error.toString()))
                        }
                    }
                    try {
                        startReport(pending.agent, session, harness.uiCatalogs.forRun(), wake = wake, runId = runId, onSetupFailure = ::failed, stops = stops)
                        return true
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        if (e is Runs.StoppedBeforeStart || e is Runs.StopRaced || e is Runs.ShutDown || e is CancellationException) restore(null)
                        else failed(e)
                        log.warn(e) { "Sub-agent report could not start in Session $session" }
                    }
                }
            }
            // A claim left by a failed settle: its run is over, so the log tells whether it took it.
            if (inbox(session).claims(session).isNotEmpty()) inbox(session).agent(session)?.let { inbox(session).reconcile(session, harness.store.entries(it, session)) { p -> p.retried() } }
            val next = inbox(session).take(session) ?: return false
            val id = next.message.id
            val agent = next.message.params.agentId
            publishQueue(agent, session)
            try { start(restored(next), stops = stops) }
            catch (e: CancellationException) {
                withContext(NonCancellable) { logged("put back $id", session) { inbox(session).unclaim(session, id) { it.retried() } } }
                currentCoroutineContext().ensureActive()
                // An observer vetoed the run, e.g. a stopped parent: try again later, not right away.
                throw VetoedRun(e)
            }
            catch (e: InputNotReady) {
                inbox(session).unclaim(session, id)
                blocked(session, true)
                publishQueue(agent, session)
                log.info { "Queued message $id waits for readiness in Session $session: ${e.message}" }
                return false
            }
            // Stopped while it was set up: its run's end put it back already.
            catch (_: Runs.StoppedBeforeStart) { return false }
            // Stopped after it was claimed and before its run was reserved: nothing ran, so put it back.
            catch (_: Runs.StopRaced) {
                inbox(session).unclaim(session, id) { it.retried() }
                return false
            }
            // Shutdown came after this step's closing check: nothing ran, so it is delivered again after a restart.
            catch (_: Runs.ShutDown) {
                inbox(session).unclaim(session, id)
                return false
            }
            catch (e: Exception) {
                if (inbox(session).claims(session).any { it.message.id == id }) {
                    fail(agent, session, id, e.message ?: "Queued message failed")
                }
            }
            return true
        }
    }

    private suspend fun <T> delivering(session: SessionId, block: suspend () -> T): T = runs.runner(session).delivering(block)

    /** Starts [p]; callers hold the delivery lane. */
    private suspend fun start(p: Pending, wake: SubAgentWake? = null, commit: suspend (suspend () -> Unit) -> Unit = { it() }, stops: Long? = null): Runs.Run {
        if (runs.isActive(p.session)) throw Runs.Busy()
        runs.runner(p.session).stopPaused = false
        inbox(p.session).openSteering(p.agent.id, p.session)
        var startingWake = wake
        val claim = inbox(p.session).claims(p.session).firstOrNull { it.message.id == p.message.id }
        try {
            return runs.admit(p.session, Admission(p.agent, p.input, stops = stops, steering = {
                inbox(p.session).drainSteering(p.session).map { pending ->
                    val kind = pending.input.kind as RunKind.Chat
                    SessionEntry.UserMessage(pending.input.text, null, kind.attachments, kind.voice, submissionId = pending.input.submissionId ?: pending.message.id, action = pending.input.action, inputs = pending.input.inputs)
                } + buildList<SessionEntry> {
                    startingWake?.let { add(it.report) }
                    startingWake = null
                    if (p.kind == Runs.Kind.User) takeRetryWakes(p.session).forEach { add(it.report) }
                    inbox(p.session).takeWake(p.session)?.take?.invoke()?.let { add(it.report) }
                }
            }, kind = p.kind, commit = { write ->
                if (claim == null) commit(write) else inbox(p.session).ack(p.session, p.message.id) { ack ->
                    val run = requireNotNull(p.input.runId).value
                    receipts.settle(harness.database, p.session, p.message.id, SubmissionConsumption(run, run, SubmissionOutcome.Consumed)) { write(); ack() }
                }
            }, reserved = {
                wake?.let { harness.log.appendAll(p.agent.id, p.session, listOf(it.saved)) }
            }, onEvent = p.onEvent, onDone = { stopped ->
                val reported = if (inbox(p.session).owed(p.session).isEmpty()) emptySet() else reportedChildren(harness.store.entries(p.agent.id, p.session))
                val error = (harness.log.completion(p.session) as? AgentEvent.RunError)?.message
                delivering(p.session) {
                    // Each step is logged on failure rather than skipping the rest; what stays claimed is settled at boot.
                    try { settle(p.agent.id, p.session, p.message.id, stopped, error) }
                    catch (e: Exception) { log.error(e) { "Queued message ${p.message.id} stays claimed in Session ${p.session}" } }
                    logged("forget reported results", p.session) { inbox(p.session).delivered(p.session, reported) }
                    val remaining = inbox(p.session).closeSteering(p.session)
                    logged("requeue steering", p.session) { inbox(p.session).requeue(p.agent.id, p.session, remaining.filter { it.unsteered == null }.map { it.retried().queued() }) }
                    if (!stopped) remaining.mapNotNull { it.unsteered }.forEach { fallback ->
                        scope.launch {
                            try { fallback() }
                            catch (e: CancellationException) { throw e }
                            catch (e: Exception) { log.warn(e) { "Sub-agent follow-up could not queue in Session ${p.session}" } }
                        }
                    }
                    if (stopped) {
                        if (!runs.runner(p.session).stopPaused) logged("pause", p.session) { inbox(p.session).pause(p.agent.id, p.session) }
                        inbox(p.session).settleWake(p.session)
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
                        inbox(p.session).requeue(p.agent.id, p.session, listOf(Queued(claim.message, claim.display, p.retried()))) { requeue ->
                            receipts.settle(harness.database, p.session, p.message.id, null) { discard(); requeue() }
                        }
                    }
                }
            }))
        } catch (e: Exception) { inbox(p.session).closeSteering(p.session); throw e }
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
    private suspend fun send(p: SendParams, requested: List<UiCatalog>?, onEvent: suspend (AgentEvent) -> Unit, runKind: Runs.Kind, unsteered: (suspend () -> Unit)?, steerAllowed: suspend () -> Boolean = { true }): SendResult? =
        path.send(NativeSend(requested, onEvent, runKind, unsteered, steerAllowed), p, p) { result, write -> receipts.admit(harness.database, p, result, write) }

    private class NativePrepared(val pending: Pending, override val activation: SessionEntry.Activation?) : Prepared {
        override val session get() = pending.session
        override val agent get() = pending.agent.id
        override val runId get() = requireNotNull(pending.input.runId)
        override val text get() = pending.message.text
    }

    private inner class NativeSend(
        val requested: List<UiCatalog>?, val onEvent: suspend (AgentEvent) -> Unit, val runKind: Runs.Kind,
        val unsteered: (suspend () -> Unit)?, val steerAllowed: suspend () -> Boolean,
    ) : SendPreparation<NativePrepared> {
        override val steers get() = true

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun before(p: SendParams) {
            p.sessionId?.let { if (runs.isDeleted(it)) raise(SessionError.NotOfAgent(it, p.agentId)) }
            // Outside the lock: the ended run's cleanup takes it.
            if (p.delivery == SendDelivery.Turn && unsteered == null) p.sessionId?.let { runs.awaitEnded(it) }
        }

        // A Session this send creates is not reachable by anyone else yet, so it needs no lane.
        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun guarded(p: SendParams, block: suspend () -> SendResult?): SendResult? {
            val session = p.sessionId ?: return block()
            // A delete can land after the check in [before].
            return try { runs.runner(session).exclusive { block() } } catch (_: Runs.Deleted) { raise(SessionError.NotOfAgent(session, p.agentId)) }
        }

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun replay(receipt: SubmissionReceipt, sent: SendParams): SendResult {
            if (!receipts.matches(receipt, sent)) raise(SessionError.Conflict("Submission identity reused with different content"))
            val agent = agent(sent.agentId)
            if (harness.store.sessions(agent.id).none { it.id == sent.sessionId }) raise(SessionError.NotOfAgent(requireNotNull(sent.sessionId), agent.id))
            val activation = if (ServerFeature.Skills in capabilities().features) harness.slashActivation(agent, sent.text) else null
            return receipts.result(receipt, sent).copy(message = activation?.second ?: sent.text, activation = activation?.first)
        }

        override suspend fun used(p: SendParams, session: SessionId, submission: String) =
            (inbox(session).queued(session) + inbox(session).claims(session)).any { it.message.id == submission } ||
                harness.store.entries(p.agentId, session).any { it is SessionEntry.UserMessage && it.submissionId == submission }

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun prepare(p: SendParams, fresh: suspend (SessionId?) -> String?): NativePrepared? {
            val submission = fresh(p.sessionId)
            val (pending, activation) = this@NativeExecution.prepare(p, requested, onEvent, runKind, unsteered, RunId(submission ?: Uuid.random().toString()), submission)
            val sessionId = pending.session
            if (unsteered != null && (inbox(sessionId).paused(sessionId) || !inbox(sessionId).steerable(sessionId) || !runs.isActive(sessionId) || !steerAllowed())) return null
            return NativePrepared(pending, activation)
        }

        override fun lifts(p: SendParams) = p.delivery != SendDelivery.Queue && unsteered == null

        override fun stops(prepared: NativePrepared) = runs.runner(prepared.session).stops

        override fun unblock(session: SessionId) = blocked(session, false)

        override fun queued(prepared: NativePrepared) = prepared.pending.queued()

        override fun pump(session: SessionId) = this@NativeExecution.pump(session)

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun steer(prepared: NativePrepared) {
            check(inbox(prepared.session).steerable(prepared.session)) { "This run cannot take steering input" }
            require(prepared.activation == null) { "Skill commands cannot steer a running turn" }
            harness.log.updateDetails(prepared.agent, prepared.session, settled = false)
            inbox(prepared.session).steer(prepared.session, prepared.pending)
        }

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun start(prepared: NativePrepared, stops: Long?, admit: SendAdmit): SendResult {
            val result = SendResult(prepared.session, prepared.runId, prepared.text, prepared.activation)
            try { this@NativeExecution.start(prepared.pending, stops = stops, commit = { write -> admit(result, write) }) }
            catch (_: Runs.StopRaced) { raise(SessionError.Conflict("Stopped before the message was sent")) }
            return result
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
        if (runs.isDeleted(sessionId)) return
        val agent = throwing<AgentError, _> { agent(agentId) }
        // No lane: a child's cleanup, which holds its own, reports here and must not wait on its parent's.
        inbox(sessionId).offerWake(agent.id, sessionId, ChildReport(agent, take, restore))
        pump(sessionId)
    }

    private suspend fun startReport(agent: Agent, sessionId: SessionId, catalogs: List<UiCatalog>, report: SessionEntry.ToolReport? = null, wake: SubAgentWake? = null, runId: RunId? = null, onSetupFailure: (suspend (Exception) -> Unit)? = null, stops: Long? = null) {
        val kind = RunKind.Chat(report = report, catalogs = catalogs, reports = toolReports(agent, sessionId, catalogs))
        if (report != null) {
            try {
                runs.admit(sessionId, Admission(agent, ExecutionInput("", kind = kind), Runs.WhenBusy.WaitThenStart, Runs.Kind.Report, onEvent = { event ->
                    if (event is AgentEvent.TextMessageEnd) reported(sessionId, event.text)
                }))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { log.warn(e) { "Background report could not start in Session $sessionId" } }
        } else {
            val input = ExecutionInput("", kind = kind, runId = runId, onSetupFailure = onSetupFailure)
            start(Pending(agent, sessionId, input, QueuedMessage(Uuid.random().toString(), ""), { event ->
                if (event is AgentEvent.TextMessageEnd) reported(sessionId, event.text)
            }, Runs.Kind.Wake), wake, stops = stops)
        }
    }

    private fun toolReports(agent: Agent, sessionId: SessionId, catalogs: List<UiCatalog>): ToolReports =
        ToolReports(scope) { startReport(agent, sessionId, catalogs, it) }

    override suspend fun stop(sessionId: SessionId) {
        val runner = runs.runnerUnlessDeleted(sessionId) ?: return
        runner.stop { try { runner.inbox.pauseForStop(sessionId) } finally { runner.inbox.settleWake(sessionId) } }
    }
}

/** Pauses [session] for a Stop, durably if its journal can be written and otherwise only until a restart. */
internal suspend fun RunInbox<*, *>.pauseForStop(session: SessionId) =
    try { pause(null, session, durable = true) }
    catch (e: Exception) { log.error(e) { "Stop's pause of Session $session isn't journalled" }; pause(null, session) }

/** The model or an attachment's input isn't ready yet, e.g. its provider is still signing in. */
class InputNotReady(message: String?) : IllegalStateException(message)

internal const val LARGE_TEXT_NEEDS_EXEC = "Large text files need an agent with exec and a model that can use tools (max 256 KB otherwise)"
