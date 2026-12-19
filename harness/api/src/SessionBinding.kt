package kinuvo.harness

import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

/** What a harness reports to its Session's runner over the life of an [ExecutionSession] (ADR 0049). */
sealed interface HarnessEvent {
    /** A turn began, ours or one the harness started by itself. [local] is the harness's own id for it, which its store writes and later events may use instead of [runId]. */
    data class TurnStarted(val runId: RunId?, val local: RunId? = null) : HarnessEvent
    data class Output(val runId: RunId, val event: AgentEvent) : HarnessEvent
    /** [entries] of [runId], or of the Session when it is null. [written] false means the harness leaves the write to the runner, which applies it in event order. */
    data class Commit(val runId: RunId?, val entries: List<SessionEntry>, val written: Boolean = true) : HarnessEvent
    /** Reported only after every producer of [runId]'s output stopped. */
    data class TurnTerminal(val runId: RunId, val outcome: RunEndOutcome, val usage: RunUsage? = null) : HarnessEvent
    /** A snapshot of [task]; compare tasks by [BackgroundTask.id]. */
    data class Background(val task: BackgroundTask) : HarnessEvent
    data class Lost(val reason: String) : HarnessEvent
}

/** Harness work outside a turn, e.g. compaction; [active] false once it is done. */
interface BackgroundTask {
    val id: String
    val owner: String
    val label: String?
    val active: Boolean
    suspend fun cancel()
}

/** The run a coroutine works for, so Server-side tool writes it makes go through [store], the run's own port, and fail once the run is sealed. */
class CallingRun(val runId: RunId, val store: RunStore) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CallingRun>
}

/** Where a runner takes harness events. An emit after the port is revoked or closed is dropped, and returns or throws promptly. */
fun interface HarnessSink {
    suspend fun emit(event: HarnessEvent)
}

/** The Session log for one generation: each write names its run, and the runner refuses a revoked run's. */
fun interface RunStore {
    suspend fun append(runId: RunId, entries: List<SessionEntry>)
    suspend fun remoteCursor(): RemoteCursor? = null
    /** One local transaction: all entries, [RemoteCursor.draft] and the complete reducer checkpoint, or none. */
    suspend fun commitRemote(commits: List<RemoteCommit>, cursor: RemoteCursor) {
        error("This host does not support atomic Remote checkpoints")
    }
}

/** What the runner has for the run in flight: steering, a wake and retry wakes, drained together at a safe point. */
fun interface SteeringSource {
    suspend fun drain(): List<SessionEntry>

    companion object {
        val None = SteeringSource { emptyList() }
    }
}

/** What [ExecutionFactory.open] gets for one (Session, generation); built only by [of]. A ported adapter reports to [events] itself; an old one goes through [bridge]. */
class SessionBinding private constructor(
    val state: ExecutionState,
    val broker: ExecutionBroker,
    val events: HarnessSink,
    val store: RunStore,
    val scope: CoroutineScope,
    private val terminals: TurnTerminals,
) {
    /** The same generation reporting through [wrap] of [events], e.g. a decorator that acts before forwarding a terminal. */
    fun withEvents(wrap: (HarnessSink) -> HarnessSink): SessionBinding {
        val wrapped = wrap(events)
        return SessionBinding(state, broker, wrapped, store, scope, TurnTerminals(wrapped))
    }

    /**
     * Opens an old session with [open] and runs it under [ExecutionSession.submit]. Its run ends and its loss reach [events], in order,
     * from one coroutine in [scope] (not Unconfined) that only closing the session stops: close it, and never join [scope] first.
     * A state is bridged once; a failed open lets the next attempt bridge again.
     */
    suspend fun bridge(open: suspend (ExecutionState, ExecutionBroker, CoroutineScope) -> ExecutionSession): ExecutionSession {
        val notifications = Notifications()
        check(state.install(notifications)) { "This execution is already bridged" }
        terminals.start(scope, notifications)
        return try { PromptBridge(open(state, broker, scope), terminals) }
        catch (e: Throwable) {
            terminals.stop()
            withContext(NonCancellable) { state.uninstall(notifications) }
            throw e
        }
    }

    companion object {
        /** [initial] is the harness session the Session was last bound to, and [changed] is told of every change to the state, e.g. to save it. */
        fun of(sessionId: SessionId, sink: ExecutionSink, events: HarnessSink, store: RunStore, scope: CoroutineScope, generation: String = Uuid.random().toString(), policyCeiling: suspend () -> PolicyCeiling = { error("Remote needs the originating Policy constraints") },
            initial: ExecutionSnapshot = ExecutionSnapshot(sessionId), changed: suspend (ExecutionSnapshot) -> Unit = {}): SessionBinding {
            val state = ExecutionState(sessionId, changed, initial, generation = generation, sink = sink, store = store, policyCeiling = policyCeiling)
            return SessionBinding(state, ExecutionBroker(state), events, store, scope, TurnTerminals(events))
        }
    }
}

/** What a bridged [ExecutionState] reports, per attempt: turn ends and the loss in publish order, and the loss again out of band. */
internal class Notifications {
    val queue = Channel<AgentEvent>(Channel.UNLIMITED)
    val lost = CompletableDeferred<Unit>()
}

/**
 * Derives each run's [HarnessEvent.TurnTerminal], and the generation's [HarnessEvent.Lost], exactly once from what an old session publishes.
 * Publishers only enqueue; one consumer emits in order. A cancelled finish of a watched run holds the consumer until its prompt settles it
 * or the execution is lost. Watches are written by the prompt's coroutine and read by the consumer, hence the volatile fields.
 */
internal class TurnTerminals(private val events: HarnessSink) {
    private val lock = Mutex()
    private val watches = mutableMapOf<RunId, Watch>() // an entry lives until its run's finish is consumed
    private val ended = mutableSetOf<RunId>() // consumer only; one entry per run of the generation
    private var lost = false
    private var consumer: Job? = null
    private var current: Notifications? = null

    /** The first transition decides: a failure recorded after the loss is ignored, and the outcome is frozen by the first [settle]. */
    class Watch(private val lost: Deferred<Unit>) {
        @Volatile var failure: String? = null
            private set
        @Volatile var stopRequested = false
        val outcome = CompletableDeferred<RunEndOutcome>()

        fun fail(message: String) {
            if (!lost.isCompleted && failure == null) failure = message
        }

        /** Runs' precedence: a stop wins, then a recorded setup failure. */
        fun settle() {
            outcome.complete(if (stopRequested) RunEndOutcome.Cancelled else failure?.let { RunEndOutcome.Failed(it) } ?: RunEndOutcome.Cancelled)
        }
    }

    fun start(scope: CoroutineScope, notifications: Notifications) {
        consumer?.cancel()
        current = notifications
        consumer = scope.launch {
            for (event in notifications.queue) {
                try { handle(event, notifications) }
                catch (e: CancellationException) { currentCoroutineContext().ensureActive() } // the lane's own cancellation, not ours
                catch (e: Exception) { /* the lane failed on this event; later ones still go out */ }
            }
        }.also { job -> job.invokeOnCompletion { notifications.queue.cancel() } }
    }

    /** Drops what is still queued; later emits are dropped too. */
    fun stop() {
        consumer?.cancel()
    }

    suspend fun watch(runId: RunId): Watch = lock.withLock { Watch(current?.lost ?: CompletableDeferred()).also { watches[runId] = it } }

    /** The bridged session was asked to stop: runs in flight end Cancelled. */
    suspend fun stopRequested() = lock.withLock { watches.values.forEach { it.stopRequested = true } }

    private suspend fun handle(event: AgentEvent, notifications: Notifications) {
        when (event) {
            is AgentEvent.RunFinished -> {
                val watch = lock.withLock { watches[event.runId] }
                try {
                    end(event.runId, when {
                        !event.cancelled -> RunEndOutcome.Completed
                        watch != null -> select<RunEndOutcome> {
                            watch.outcome.onAwait { it }
                            notifications.lost.onAwait { watch.settle(); watch.outcome.getCompleted() }
                        }
                        else -> RunEndOutcome.Cancelled
                    })
                } finally { lock.withLock { watches.remove(event.runId) } }
            }
            is AgentEvent.RunError -> { lock.withLock { watches.remove(event.runId) }; end(event.runId, RunEndOutcome.Failed(event.message)) }
            is AgentEvent.ExecutionPhaseChanged -> if (!lost) { lost = true; events.emit(HarnessEvent.Lost("Harness connection lost")) }
            else -> Unit
        }
    }

    private suspend fun end(runId: RunId, outcome: RunEndOutcome) {
        if (ended.add(runId)) events.emit(HarnessEvent.TurnTerminal(runId, outcome))
    }
}

/** Runs a session that only knows [ExecutionSession.prompt] under [ExecutionSession.submit]. */
class PromptBridge internal constructor(private val session: ExecutionSession, private val terminals: TurnTerminals?) : ExecutionSession by session {
    constructor(session: ExecutionSession) : this(session, null)

    override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
        val merged = input.copy(steering = { input.steering() + steering.drain() })
        val runId = input.runId
        val failed = input.onSetupFailure
        if (terminals == null || runId == null || failed == null) return session.prompt(merged)
        val watch = terminals.watch(runId)
        try {
            return session.prompt(merged.copy(onSetupFailure = { e -> watch.fail(e.message ?: e.toString()); failed(e) }))
        } catch (e: CancellationException) {
            watch.stopRequested = true
            throw e
        } catch (e: Exception) {
            watch.fail(e.message ?: e.toString())
            throw e
        } finally {
            watch.settle()
        }
    }

    /** What the runner calls to stop the run in flight; a bridged run that was stopped ends Cancelled. */
    override suspend fun cancel() {
        terminals?.stopRequested()
        session.cancel()
    }

    override suspend fun close() {
        try { session.close() } finally { terminals?.stop() }
    }
}
