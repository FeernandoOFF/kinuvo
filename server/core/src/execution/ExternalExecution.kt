package kinuvo.server.execution

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.harness.ExecutionDispatch
import kinuvo.protocol.agent.AgentError
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.session.*
import kinuvo.server.AgentRuntime
import kinuvo.server.RunObserver
import kinuvo.server.Runs
import kinuvo.server.ServerError
import kinuvo.server.SubAgentWake
import kinuvo.server.storage.SubmissionReceipt
import kinuvo.server.storage.SubmissionConsumption
import kinuvo.server.storage.SubmissionOutcome
import kinuvo.server.throwing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger("kinuvo.server")

private const val RESUME_CAP = 4

/**
 * Runs the Agents of external harnesses: a turn is a run of its Session's [SessionRunner], over the durable binding [bindings] keeps. Its
 * inbox, queue delivery and Sub-agent wakes live on that runner, as the built-in ones do in [NativeExecution].
 */
internal class ExternalExecution(
    private val harness: AgentRuntime,
    private val bindings: ExecutionBindings,
    private val runs: Runs,
    private val turns: ExternalTurns,
    resumeCap: Int = RESUME_CAP,
    private val newSession: suspend (AgentId) -> SessionInfo,
) : ExecutionDispatch {
    private val receipts = harness.submissionReceipts
    private val path = SendPath(harness, runs)
    /** Caps the Lost Sessions resuming at once, so a Server starting with many of them doesn't open every harness together. */
    private val resumes = Semaphore(resumeCap)
    /** Set as the Server shuts down, so queued messages stay journalled instead of racing closing harnesses. */
    @Volatile private var closing = false
    internal var retry = DeliveryRetry()

    fun close() { closing = true }

    private fun inbox(session: SessionId) = runs.runner(session).inbox

    private suspend fun resumeLost(session: SessionId) = resumes.withPermit { bindings.autoResume(session) }

    private suspend fun publishQueue(agent: AgentId, session: SessionId) =
        harness.log.publish(agent, session, AgentEvent.QueueChanged(inbox(session).queued(session).map { it.display }))

    /** Forgets a Session's reported results once its run ends, then delivers what's next. Claims are the pump's. */
    val observer = object : RunObserver {
        override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {
            if (!bindings.isBound(session)) return
            val runner = runs.runnerUnlessDeleted(session) ?: return
            val reported = if (runner.inbox.owed(session).isEmpty()) emptySet() else reportedChildren(harness.store.entries(agent, session))
            runner.delivering {
                try { runner.inbox.delivered(session, reported) }
                catch (e: Exception) { logger.error(e) { "Inbox of Session $session could not forget reported results" } }
                if (!closing && (runner.inbox.hasWake(session) || (!runner.inbox.paused(session) && runner.inbox.hasQueued(session)))) runner.pump(delivery)
            }
        }
    }

    /** Delivers what was journalled for external Session [record] before the Server stopped, once its inbox is restored. */
    internal suspend fun deliverRestored(record: InboxRecord) = runs.runner(record.sessionId).exclusive {
        publishQueue(record.agentId, record.sessionId)
        runs.runner(record.sessionId).pump(delivery)
    }

    /** Delivers what waits in external Session [id], e.g. once it was resumed. */
    internal suspend fun deliver(id: SessionId) {
        val runner = runs.runnerUnlessDeleted(id) ?: return
        runner.exclusive {
            val agent = runner.inbox.agent(id) ?: return@exclusive
            if (runner.inbox.hasWake(id) || (!runner.inbox.paused(id) && runner.inbox.hasQueued(id))) runner.pump(delivery)
        }
    }

    /**
     * Settles external claim [message] once its send returned or failed: acked if the log shows its run took it, put back if its send failed while
     * delivery may not run, and otherwise recorded as failed, then acked. Only this message's own claim is touched: the pump claims one at a time.
     */
    private suspend fun settle(agent: AgentId, id: SessionId, message: String, error: Exception?) {
        val inbox = inbox(id)
        if (inbox.claims(id).none { it.message.id == message }) return
        when {
            admitted(harness.store.entries(agent, id), message) -> inbox.ack(id, message)
            error != null && (closing || runs.isShut || inbox.paused(id) || !bindings.isDeliverable(id) || runs.isActive(id)) -> { inbox.unclaim(id, message); publishQueue(agent, id) }
            else -> {
                val reason = error?.message ?: "Its run ended before taking it"
                harness.log.queuedFailed(agent, id, message, reason) { write ->
                    inbox.ack(id, message) { ack ->
                        receipts.settle(harness.database, id, message, SubmissionConsumption(null, null, SubmissionOutcome.Failed, reason)) { write(); ack() }
                    }
                }
            }
        }
    }

    internal val delivery = object : Delivery {
        override val closing get() = this@ExternalExecution.closing || runs.isShut
        override val retry get() = this@ExternalExecution.retry
        override suspend fun ready(session: SessionId) = harness.interactions.awaitClear(session)
        override fun closed(session: SessionId) = runs.isDeleted(session) || inbox(session).closed(session)
        // A closed or archived execution keeps its queue; a lost one resumes for it.
        override fun pending(session: SessionId) = !runs.isDeleted(session) && (inbox(session).hasWake(session) ||
            inbox(session).claims(session).isNotEmpty() || (!inbox(session).paused(session) && inbox(session).hasQueued(session) &&
                (bindings.isDeliverable(session) || bindings.isResumable(session))))

        override suspend fun stalled(session: SessionId, error: Exception) {
            if (runs.isDeleted(session)) return
            inbox(session).agent(session)?.let { a -> try { harness.log.deliveryStalled(a, session, error) } catch (n: Exception) { logger.warn(n) { "Stalled delivery notice not saved" } } }
        }

        override suspend fun step(session: SessionId): Boolean {
            if (runs.isDeleted(session)) return false
            if (runs.isActive(session) || harness.interactions.open(session)) return true
            val inbox = inbox(session)
            val stops = runs.runner(session).stops
            val resumed = bindings.isResumable(session) && (inbox.hasWake(session) || !inbox.paused(session) && inbox.hasQueued(session))
            if (resumed) resumeLost(session)
            inbox.takeWake(session)?.let { pending ->
                inbox.settleWake(session)
                val wake = pending.take()
                if (wake != null) {
                    suspend fun restore(error: Exception?) { inbox.owe(pending.agent.id, session, wake.children); pending.restore(wake, error) }
                    try { turns.send(SendParams(pending.agent.id, session, wake.report.content), wake.saved, onRejected = { restore(it) }, onStopped = { restore(null) }, kind = Runs.Kind.Wake, stops = stops) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        withContext(NonCancellable) { restore(if (e is Runs.StopRaced || e is Runs.ShutDown) null else e) }
                        logger.warn(e) { "Sub-agent report could not start in Session $session" }
                    }
                    return true
                }
            }
            // A claim left by a failed settle: its send is over, so the log tells whether its run took it.
            if (inbox.claims(session).isNotEmpty()) inbox.agent(session)?.let { inbox.reconcile(session, harness.store.entries(it, session)); publishQueue(it, session) }
            // Lost again right after its resume: the pump backs off before resuming it once more.
            if (!bindings.isDeliverable(session)) return if (resumed) throw IllegalStateException("Harness connection lost after resume") else false
            val next = inbox.take(session)?.also { inbox.agent(session)?.let { agent -> publishQueue(agent, session) } } ?: return false
            val message = next.message
            val agent = message.params.agentId
            try {
                turns.send(message.params.copy(delivery = SendDelivery.Turn, submissionId = message.id), null,
                    kind = Runs.Kind.entries.firstOrNull { it.name == message.kind } ?: Runs.Kind.User, stops = stops, commit = { result, write ->
                        val attempt = bindings.record(session).generation
                        inbox.ack(session, message.id) { ack ->
                            receipts.settle(harness.database, session, message.id, SubmissionConsumption(result.runId.value, attempt, SubmissionOutcome.Consumed)) { write(); ack() }
                        }
                    })
            } catch (e: CancellationException) {
                withContext(NonCancellable) { inbox.unclaim(session, message.id); publishQueue(agent, session) }
                currentCoroutineContext().ensureActive()
                // An observer vetoed the run, e.g. a stopped parent: try again later, not right away.
                throw VetoedRun(e)
            } catch (e: Runs.StoppedBeforeStart) {
                // Its run's end put it back already.
                return false
            } catch (e: Runs.StopRaced) {
                inbox.unclaim(session, message.id); publishQueue(agent, session)
                return false
            } catch (e: Runs.ShutDown) {
                inbox.unclaim(session, message.id); publishQueue(agent, session)
                return false
            } catch (e: Exception) {
                settle(agent, session, message.id, e)
                val moved = runs.isActive(session) || inbox.queued(session).firstOrNull()?.message?.id != message.id
                if (resumed && !moved) throw e
                return moved
            }
            settle(agent, session, message.id, null)
            return true
        }
    }

    /** Offers a Sub-agent's report to external Session [id], delivered once it is idle with nothing to answer. */
    internal suspend fun report(agent: AgentId, id: SessionId, take: suspend () -> SubAgentWake?, restore: suspend (SubAgentWake, Exception?) -> Boolean) {
        val registration = bindings.registrationOrArchived(agent) ?: return
        val runner = runs.runnerUnlessDeleted(id) ?: return
        // No lane: a child's cleanup, which holds its own, reports here and must not wait on its parent's.
        runner.inbox.offerWake(agent, id, ChildReport(registration.serverToolAgent(), take, restore))
        runner.pump(delivery)
    }

    /** Sends [params] to its external Session, or a new one: now, or queued behind the run in flight as [params] asks. */
    suspend fun send(params: SendParams, kind: Runs.Kind, commit: SendAdmit): SendResult = throwing<ServerError, _> {
        send(params, params, kind, { it() }, commit)
    }

    /** As [send] for [params] normalized from [sent], which keys its receipt, under what [guard] holds. */
    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun send(sent: SendParams, params: SendParams, kind: Runs.Kind, guard: suspend (suspend () -> SendResult?) -> SendResult?, commit: SendAdmit): SendResult =
        requireNotNull(path.send(ExternalSend(kind, guard), sent, params, commit))

    private class ExternalPrepared(override val session: SessionId, val params: SendParams, val submission: String?, override val runId: RunId) : Prepared {
        override val agent get() = params.agentId
        override val text get() = params.text
        override val activation: SessionEntry.Activation? get() = null
    }

    private inner class ExternalSend(val kind: Runs.Kind, val guard: suspend (suspend () -> SendResult?) -> SendResult?) : SendPreparation<ExternalPrepared> {
        private fun SendParams.asTurn() = copy(delivery = if (delivery == SendDelivery.QueueIfBusy) SendDelivery.Turn else delivery)

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun guarded(p: SendParams, block: suspend () -> SendResult?) = guard(block)

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun replay(receipt: SubmissionReceipt, sent: SendParams): SendResult {
            require(bindings.isBound(requireNotNull(sent.sessionId)) && bindings.sessionAgent(sent.sessionId!!) == sent.agentId) { "Session does not belong to this Agent" }
            if (!receipts.matches(receipt, sent)) raise(SessionError.Conflict("Submission identity reused with different content"))
            return receipts.result(receipt, sent)
        }

        override suspend fun direct(p: SendParams, admit: SendAdmit) =
            if (p.sessionId == null && p.delivery != SendDelivery.Queue) turns.send(p.asTurn(), null, kind = kind, commit = admit) else null

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun prepare(p: SendParams, fresh: suspend (SessionId?) -> String?): ExternalPrepared {
            val id = p.sessionId ?: newSession(p.agentId).id
            require(bindings.owns(id) && bindings.sessionAgent(id) == p.agentId) { "Session does not belong to this Agent" }
            val submission = fresh(id)
            return ExternalPrepared(id, p, submission, RunId(submission ?: Uuid.random().toString()))
        }

        override suspend fun used(p: SendParams, session: SessionId, submission: String): Boolean {
            val inbox = inbox(session)
            return submission in bindings.record(session).submissions || (inbox.queued(session) + inbox.claims(session)).any { it.message.id == submission }
        }

        override suspend fun <T> laned(session: SessionId, block: suspend () -> T) = runs.runner(session).exclusive { block() }

        override suspend fun ready(prepared: ExternalPrepared, p: SendParams) {
            if (p.delivery != SendDelivery.Queue && bindings.isLost(prepared.session)) resumes.withPermit { bindings.resumeForSend(prepared.session) }
        }

        override fun queued(prepared: ExternalPrepared): Queued<Pending> {
            val id = prepared.runId.value
            return Queued(InboxMessage(id, prepared.params.copy(sessionId = prepared.session, submissionId = id), kind.name), QueuedMessage(id, prepared.text), null)
        }

        override fun pump(session: SessionId) = runs.runner(session).pump(delivery)

        context(_: Raise<AgentError>, _: Raise<SessionError>)
        override suspend fun start(prepared: ExternalPrepared, stops: Long?, admit: SendAdmit) =
            turns.send(prepared.params.asTurn().copy(sessionId = prepared.session, submissionId = prepared.submission), null, kind = kind, commit = admit)
    }

    suspend fun cancelQueued(params: CancelQueuedParams) {
        require(bindings.sessionAgent(params.sessionId) == params.agentId) { "Session does not belong to this Agent" }
        val runner = runs.runner(params.sessionId)
        runner.exclusive {
            if (runner.inbox.cancel(params.sessionId, params.id) { write ->
                receipts.settle(harness.database, params.sessionId, params.id, SubmissionConsumption(null, null, SubmissionOutcome.Cancelled), write)
            } && !closing) runner.pump(delivery)
            publishQueue(params.agentId, params.sessionId)
        }
    }

    override suspend fun create(agentId: AgentId) = newSession(agentId)

    override suspend fun snapshot(agentId: AgentId, sessionId: SessionId): ExecutionSnapshot { bindings.session(agentId, sessionId); return bindings.snapshot(sessionId) }

    override suspend fun answer(answer: RespondParams) = bindings.answer(answer)

    override suspend fun send(params: SendParams) = turns.send(params, null)

    /** Stops [sessionId]'s run, and keeps its queued messages from starting until it is sent to again. */
    override suspend fun stop(sessionId: SessionId) {
        val runner = runs.runnerUnlessDeleted(sessionId) ?: return
        runner.stop { try { runner.inbox.pauseForStop(sessionId) } finally { runner.inbox.settleWake(sessionId) } }
    }

    /** Stops what runs in a Session that is about to be deleted, then removes its binding. */
    internal suspend fun delete(agent: AgentId, id: SessionId) {
        try { withTimeoutOrNull(runs.deleteStopTimeout) { stop(id) } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Discard the connection even if the harness rejected cancellation. */ }
        bindings.delete(agent, id)
    }
}
