package kinuvo.harness.remote

import kinuvo.harness.*
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.plugin.Remote
import kinuvo.server.plugin.RemoteFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Duration.Companion.seconds

internal suspend fun openRemoteView(
    remote: Remote,
    readiness: suspend (String, Boolean, String) -> Unit,
    config: HarnessConnection,
    registration: AgentRegistration,
    state: ExecutionState,
    broker: ExecutionBroker,
    scope: CoroutineScope,
    events: HarnessSink,
    store: RunStore,
): ExecutionSession {
    val source = remote.connect((config.connection as ExecutionConnection.Remote).serverId)
    val lane = EventLane(events).also { it.start(scope) }
    try {
        val agent = AgentId(requireNotNull(registration.remoteAgentId))
        val saved = store.remoteCursor()
        val previous = state.snapshot().externalSessionId?.let(::SessionId)
        val ceiling = state.policyCeiling()
        val confirmation = source.confirm(RemotePolicyParams(agent, ceiling, saved?.sessionId ?: previous))
        require(confirmation.enforced && confirmation.ceiling == ceiling) { "Remote Policy ceiling is unconfirmed" }
        val session = saved?.sessionId ?: previous ?: source.create(RemoteCreateParams(agent, ceiling))
        require(previous == null || previous == session) { "Remote Session changed" }
        state.reference(session.value)
        var cursor = saved?.copy(lost = false) ?: RemoteCursor(session)
        val lock = Mutex()
        var lostReported = false
        val sink = state.boundSink()
        val cancelParams = SessionParams(agent, session)
        // The submission a Stop's cancel reached the source before it had a receipt for; guarded by [pending], which no network call holds.
        val pending = Mutex()
        var cancelFor: String? = null
        // Submissions whose send was cancelled while the source had no receipt, with how often each was looked up; one that lands late is cancelled there.
        val abandoned = mutableMapOf<String, Int>()
        // The submissions whose send has not returned; guarded by [lock].
        val sending = mutableSetOf<String>()

        fun accepted(id: String, value: RemoteSubmission) = value.receipt != null || cursor.runs.values.any { it.submissionId == id }

        suspend fun apply(transition: RemoteTransition) {
            store.commitRemote(transition.commits, transition.cursor)
            val again = pending.withLock {
                cursor = transition.cursor
                val id = cancelFor ?: return@withLock false
                val value = cursor.submissions[id]
                if (value == null || value.terminal || cursor.lost) { cancelFor = null; false }
                else accepted(id, value).also { if (it) cancelFor = null }
            }
            // A cancel that reached the source before it had the prompt did nothing; it goes again once the source shows the prompt.
            if (again) scope.launch { runCatching { source.cancel(cancelParams) } }
            for (event in transition.events.filterIsInstance<HarnessEvent.Output>()) {
                when (val output = event.event) {
                    is AgentEvent.InteractionRequested -> state.request(output.interaction)
                    is AgentEvent.InteractionResolved -> state.resolve(output.id)
                    else -> sink.publish(output)
                }
                lane.send(event)
            }
            for (commit in transition.commits) {
                state.committed(commit.entries)
                lane.send(HarnessEvent.Commit(commit.runId, commit.entries))
            }
            for (event in transition.events) when (event) {
                is HarnessEvent.Output -> Unit
                is HarnessEvent.TurnTerminal -> {
                    when (val outcome = event.outcome) {
                        is RunEndOutcome.Failed -> sink.publish(AgentEvent.RunError(event.runId, outcome.message))
                        else -> sink.publish(AgentEvent.RunFinished(event.runId, event.outcome == RunEndOutcome.Cancelled))
                    }
                    sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                    lane.send(event)
                }
                is HarnessEvent.Lost -> {
                    if (!lostReported) {
                        lostReported = true
                        try { broker.lost() } finally { lane.send(event) }
                    }
                }
                else -> lane.send(event)
            }
        }

        suspend fun catchUp(cutoff: Int, rewrite: Long?) {
            while (cursor.position < cutoff && !cursor.lost) {
                val page = source.history(HistoryRangeParams(agent, session, cursor.position, cutoff, rewrite, 200))
                check(page.rewrite == rewrite && page.next in (cursor.position + 1)..cutoff) { "Remote history range changed" }
                for (entry in page.entries) apply(RemoteReducer(cursor).change(session, entry))
                check(cursor.position == page.next) { "Remote history range gap" }
            }
        }

        suspend fun abandon(id: String) = lock.withLock {
            // Bounded, so a Stop still ends when the source can't answer.
            val receipt = withTimeoutOrNull(ABANDON_RECEIPT_TIMEOUT) { runCatching { source.receipt(RemoteReceiptParams(agent, session, id)) }.getOrNull() }
            if (receipt != null) apply(RemoteReducer(cursor).receipt(id, receipt))
            else { abandoned[id] = 0; apply(RemoteReducer(cursor).abandoned(id)) }
        }

        /** Settles earlier submissions whose send failed: one the source never got ends here, so it can't block the next. */
        suspend fun settleUndelivered(next: String) {
            for ((id, submission) in cursor.submissions) if (id != next && id !in sending && !submission.terminal && !accepted(id, submission)) {
                val receipt = source.receipt(RemoteReceiptParams(agent, session, id))
                if (receipt != null) apply(RemoteReducer(cursor).receipt(id, receipt))
                else { abandoned[id] = 0; apply(RemoteReducer(cursor).undelivered(id)) }
            }
        }

        suspend fun receipts() {
            // A later submission the source accepted is past any abandoned one.
            if (cursor.submissions.values.any { !it.terminal && it.receipt != null }) abandoned.clear()
            for ((id, checks) in abandoned.toList()) {
                val landed = runCatching { source.receipt(RemoteReceiptParams(agent, session, id)) }.getOrNull()
                if (landed == null) { if (checks + 1 >= ABANDONED_CHECKS) abandoned -= id else abandoned[id] = checks + 1; continue }
                abandoned -= id
                if (landed.outcome == null && cursor.submissions.values.all { it.terminal }) runCatching { source.cancel(cancelParams) }
            }
            for ((id, submission) in cursor.submissions) if (!submission.terminal) {
                val receipt = source.receipt(RemoteReceiptParams(agent, session, id))
                if (receipt != null) apply(RemoteReducer(cursor).receipt(id, receipt))
                else if (submission.receipt != null) apply(RemoteReducer(cursor).lost("The source no longer retains the submission receipt"))
            }
        }

        val view = source.view(SubscribeParams(agent, session, after = cursor.position, rewrite = cursor.rewrite))
        val watching = scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                view.collect { update ->
                    lock.withLock {
                        when (update) {
                            is Remote.Update.Snapshot -> if (update.sessionId == session) {
                                apply(RemoteReducer(cursor).beginSnapshot(session, update.value))
                                catchUp(update.value.seq, update.value.rewrite)
                                apply(RemoteReducer(cursor).snapshot(session, update.value))
                            }
                            is Remote.Update.Delta -> if (update.sessionId == session) {
                                catchUp(update.value.seq, cursor.rewrite)
                                apply(RemoteReducer(cursor).change(session, update.value.change))
                            }
                        }
                        if (!cursor.lost) { receipts(); readiness(config.id, true, "") }
                    }
                }
                lock.withLock { apply(RemoteReducer(cursor).lost("The source view closed")) }
            } catch (e: CancellationException) {
                if (currentCoroutineContext().isActive) lock.withLock { apply(RemoteReducer(cursor).lost("Remote event delivery failed")) }
                throw e
            }
            catch (e: Exception) {
                lock.withLock {
                    try { apply(RemoteReducer(cursor).lost("The source could not confirm its execution history")) }
                    catch (_: Exception) {
                        if (!lostReported) { lostReported = true; try { broker.lost() } finally { lane.send(HarnessEvent.Lost("Remote checkpoint failed")) } }
                    }
                }
            } finally { withContext(NonCancellable) { source.close() } }
        }
        return object : ExecutionSession {
            override val capabilities = ExecutionCapabilities(resume = true, cancel = true, questions = true, approvals = true)
            override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
                require(input.attachments.isEmpty()) { "Remote attachments are unsupported" }
                val id = requireNotNull(input.submissionId) { "Remote submission needs its local admission identity" }
                val run = requireNotNull(input.runId) { "Remote submission needs its admitted run" }
                lock.withLock { sending += id }
                try { return deliver(id, run, input) } finally { withContext(NonCancellable) { lock.withLock { sending -= id } } }
            }
            private suspend fun deliver(id: String, run: RunId, input: ExecutionInput): ExecutionAcceptance {
                val completed = try {
                    lock.withLock {
                        check(!cursor.lost && !lostReported) { "The source connection is lost" }
                        settleUndelivered(id)
                        if (cursor.submissions.any { it.key != id && !it.value.terminal }) throw ExecutionRejected("The source is already running a turn")
                        val admitted = id in cursor.submissions
                        apply(RemoteReducer(cursor).admit(id, run))
                        if (!admitted) lane.send(HarnessEvent.TurnStarted(run))
                        cursor.submissions.getValue(id).terminal
                    }
                } catch (e: CancellationException) {
                    // Admitted or not, the turn must still report its end.
                    withContext(NonCancellable) { if (id in cursor.submissions) runCatching { abandon(id) } else lane.send(HarnessEvent.TurnTerminal(run, RunEndOutcome.Cancelled)) }
                    throw e
                }
                if (completed) return ExecutionAcceptance()
                val receipt = try {
                    source.send(RemoteSendParams(SendParams(agent, session, messageText(input.text, input.inputs), submissionId = id, action = input.action), state.policyCeiling()))
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { runCatching { abandon(id) } }
                    throw e
                } catch (e: RemoteFailure) {
                    if (e.code in setOf(WireErrorCode.InvalidParams, WireErrorCode.NotFound, WireErrorCode.Forbidden, WireErrorCode.Conflict)) {
                        lock.withLock { apply(RemoteReducer(cursor).rejected(id, e.message ?: "Remote prompt rejected")) }
                        throw ExecutionRejected(e.message ?: "Remote prompt rejected", e)
                    }
                    throw e
                }
                require(receipt.sessionId == session) { "Remote receipt belongs to another Session" }
                lock.withLock { apply(RemoteReducer(cursor).receipt(id, RemoteReceipt(receipt.runId.value, receipt.queued))) }
                return ExecutionAcceptance()
            }
            override suspend fun cancel() {
                pending.withLock { cursor.submissions.entries.firstOrNull { (id, it) -> !it.terminal && !accepted(id, it) }?.let { cancelFor = it.key } }
                source.cancel(cancelParams)
            }
            override suspend fun respond(requestId: InteractionId, answer: InteractionAnswer): Boolean {
                return source.answer(RemoteAnswerParams(agent, RespondParams(session, requestId, answer)))
            }
            override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) { respond(requestId, answer) }
            override suspend fun close() { try { watching.cancelAndJoin() } finally { source.close(); lane.close() } }
        }
    } catch (e: Throwable) { source.close(); lane.close(); throw e }
}

private val ABANDON_RECEIPT_TIMEOUT = 5.seconds
private const val ABANDONED_CHECKS = 20
