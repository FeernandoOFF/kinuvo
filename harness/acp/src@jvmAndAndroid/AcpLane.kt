package kinuvo.harness.acp

import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessSink
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * What a ported ACP session owes its runner's lane. The reducer queues events here and never waits; one consumer owned by the binding's scope
 * sends them in order. A submitted turn's events wait at the consumer until it can no longer be rejected, so a rejected submit leaves the lane
 * silent, while earlier events don't wait.
 */
internal class AcpLane(private val events: HarnessSink) {
    private enum class Decision { Release, Discard, Adopt }

    /** The turn a submit reserved: [requested] is the run the runner dispatched, [own] the reducer's id for the same turn. */
    private class Submission(val requested: RunId, val own: RunId) {
        val decision = CompletableDeferred<Decision>()
    }

    private class Item(val event: HarnessEvent, val submission: Submission?)

    private val box = Mutex()
    private val outbox = Channel<Item>(Channel.UNLIMITED)
    private var submission: Submission? = null
    private var current: RunId? = null
    private var reserved: RunId? = null
    private var pendingStart = false
    private var refusedRun: RunId? = null
    @Volatile private var consumer: Job? = null

    /** Starts the consumer as a child of [scope]; cancelling either [scope] or [close] stops it. */
    fun start(scope: CoroutineScope) { consumer = scope.launch { consume() } }

    /** A turn began; [requested] is the run the runner dispatched, bound as the prompt is sent, so only that turn is held until it can't be rejected. */
    suspend fun started(requested: RunId?, own: RunId, dispatched: Boolean) = box.withLock {
        settle(Decision.Release)
        submission = if (dispatched) Submission(requested ?: own, own) else null
        reserved = if (dispatched) requested ?: own else null
        pendingStart = false
        current = requested ?: own
        queue(HarnessEvent.TurnStarted(requested, own))
    }

    /** The submitted turn can no longer be rejected. */
    suspend fun release() = box.withLock { settle(Decision.Release) }

    /** True once the submitted turn's start has gone out, so a refusal can no longer be silent. */
    suspend fun escaped() = box.withLock { reserved != null && submission == null }

    /** The harness refused a turn whose start already went out: it ends as failed, and the harness's own turn carries on as a new one. */
    suspend fun refused() = box.withLock {
        val run = reserved ?: return@withLock
        reserved = null
        current = null
        pendingStart = true
        refusedRun = run
        queue(HarnessEvent.TurnTerminal(run, RunEndOutcome.Failed("rejected")))
    }

    private fun begin(own: RunId) {
        if (!pendingStart) return
        pendingStart = false
        current = if (own == refusedRun) RunId("${own.value}~") else own
        refusedRun = null
        queue(HarnessEvent.TurnStarted(null, current))
    }

    suspend fun output(event: AgentEvent, own: RunId) = box.withLock {
        begin(own)
        if (event is AgentEvent.ExecutionPhaseChanged && current == null) return@withLock
        if (event !is AgentEvent.ExecutionPhaseChanged) settle(Decision.Release)
        queue(HarnessEvent.Output(current ?: own, event))
    }

    suspend fun commit(entries: List<SessionEntry>, own: RunId) = box.withLock { begin(own); queue(HarnessEvent.Commit(current ?: own, entries, written = false)) }

    /** A write between turns, e.g. a compaction Notice: the Session's, not a run's, and never held for a submission. */
    suspend fun sessionCommit(entries: List<SessionEntry>) = box.withLock { outbox.trySend(Item(HarnessEvent.Commit(null, entries, written = false), null)) }

    suspend fun ended(outcome: RunEndOutcome, own: RunId) = box.withLock {
        begin(own)
        val run = current ?: own
        current = null
        reserved = null
        settle(Decision.Release)
        queue(HarnessEvent.TurnTerminal(run, outcome))
    }

    suspend fun lost() = box.withLock {
        settle(Decision.Release)
        queue(HarnessEvent.Lost("Harness connection lost"))
    }

    /** The turn was cancelled before its prompt reached the harness, so no terminal will ever come from it: the lane reports its end itself. */
    suspend fun abandoned(requested: RunId, began: Boolean) = box.withLock {
        settle(Decision.Release)
        if (began) { current = null; reserved = null }
        outbox.trySend(Item(HarnessEvent.TurnTerminal(requested, RunEndOutcome.Cancelled), null))
    }

    /** A rejected prompt began no turn the runner knows of; only what that turn queued is dropped. */
    suspend fun discard() = box.withLock {
        settle(Decision.Discard)
        reserved = null
        current = null
    }

    /** The harness started this turn itself before our prompt was sent: it goes on as a harness-initiated turn under its own id. */
    suspend fun adopt() = box.withLock {
        val held = submission ?: return@withLock
        current = held.own
        reserved = null
        settle(Decision.Adopt)
    }

    /** Stops the consumer and drops what is buffered. */
    fun close() {
        outbox.cancel()
        consumer?.cancel()
    }

    /** Ends the lane once what is buffered is sent; the consumer still stops with its scope. */
    fun finish() { outbox.close() }

    private suspend fun consume() {
        for (item in outbox) {
            try {
                val decision = item.submission?.decision?.await()
                if (decision == Decision.Discard) continue
                events.emit(if (decision == Decision.Adopt) item.event.adopted(item.submission!!) else item.event)
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
            } catch (e: Exception) { /* the lane drops it */ }
        }
    }

    private fun HarnessEvent.adopted(held: Submission): HarnessEvent = when (this) {
        is HarnessEvent.TurnStarted -> HarnessEvent.TurnStarted(null, held.own)
        is HarnessEvent.Output -> if (runId == held.requested) copy(runId = held.own) else this
        is HarnessEvent.Commit -> if (runId != null && runId == held.requested) copy(runId = held.own) else this
        is HarnessEvent.TurnTerminal -> if (runId == held.requested) copy(runId = held.own) else this
        else -> this
    }

    private fun settle(decision: Decision) { submission?.decision?.complete(decision); submission = null }

    private fun queue(event: HarnessEvent) { outbox.trySend(Item(event, submission)) }
}

/**
 * The reducer's sink under a runner. Its output is copied to the lane except the turn's own start and end, which the lane gets as
 * [HarnessEvent.TurnStarted] and [HarnessEvent.TurnTerminal] and the runner alone publishes to clients. Entries are not written here: the
 * lane carries them to the runner in order, as the run's, or as the Session's when no turn is active.
 */
internal class LanedSink(private val real: ExecutionSink, private val lane: AcpLane, private val own: () -> RunId, private val active: () -> Boolean = { true }, private val committed: suspend (List<SessionEntry>) -> Unit = {}) : ExecutionSink {
    override suspend fun publish(event: AgentEvent) {
        if (event is AgentEvent.RunStarted || event is AgentEvent.RunFinished || event is AgentEvent.RunError) return
        real.publish(event)
        lane.output(event, own())
    }

    override suspend fun commit(entries: List<SessionEntry>) {
        committed(entries)
        if (active()) lane.commit(entries, own()) else lane.sessionCommit(entries)
    }
}
