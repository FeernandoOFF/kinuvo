package kinuvo.harness

import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.CoroutineScope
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

/** What [ExecutionFactory.open] gets for one (Session, generation); built only by [of]. An adapter reports to [events] itself. */
class SessionBinding private constructor(
    val state: ExecutionState,
    val broker: ExecutionBroker,
    val events: HarnessSink,
    val store: RunStore,
    val scope: CoroutineScope,
) {
    /** The same generation reporting through [wrap] of [events], e.g. a decorator that acts before forwarding a terminal. */
    fun withEvents(wrap: (HarnessSink) -> HarnessSink): SessionBinding {
        val wrapped = wrap(events)
        return SessionBinding(state, broker, wrapped, store, scope)
    }

    companion object {
        /** [initial] is the harness session the Session was last bound to, and [changed] is told of every change to the state, e.g. to save it. */
        fun of(sessionId: SessionId, sink: ExecutionSink, events: HarnessSink, store: RunStore, scope: CoroutineScope, generation: String = Uuid.random().toString(), policyCeiling: suspend () -> PolicyCeiling = { error("Remote needs the originating Policy constraints") },
            initial: ExecutionSnapshot = ExecutionSnapshot(sessionId), changed: suspend (ExecutionSnapshot) -> Unit = {}): SessionBinding {
            val state = ExecutionState(sessionId, changed, initial, generation = generation, sink = sink, store = store, policyCeiling = policyCeiling)
            return SessionBinding(state, ExecutionBroker(state), events, store, scope)
        }
    }
}

/** The Notice for a native harness's delegated Kinuvo tool calls that never reached Kinuvo, or null when all arrived or the turn was cancelled. */
fun unreachedCallsNotice(terminal: HarnessEvent.TurnTerminal, missing: Int): SessionEntry.Notice? =
    if (missing <= 0 || terminal.outcome == RunEndOutcome.Cancelled) null
    else SessionEntry.Notice("${terminal.runId.value}:mcp-calls-unreached", "harness_call_failed", "$missing Kinuvo tool ${if (missing == 1) "call" else "calls"} did not reach Kinuvo and left no result.")
