package kinuvo.server

import co.touchlab.stately.collections.ConcurrentMutableMap
import kinuvo.harness.Agent
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionInput
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.execution.Admission
import kinuvo.server.execution.SessionRunner
import kinuvo.sources.IdSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** How many runs are going and how many events they've produced, e.g. for a host keeping them alive in the background. */
data class RunActivity(val runs: Int = 0, val steps: Long = 0)

/**
 * The active runs, at most one per Session, each driven by its Session's [SessionRunner], which opens its built-in session once per Session. They
 * belong to the server: they outlive the client that started them.
 */
class Runs(
    internal val log: SessionLog,
    internal val scope: CoroutineScope,
    internal val factory: ExecutionFactory,
    internal val ids: IdSource,
    internal val observers: RunObservers = RunObservers(),
) {
    class Run(val id: RunId, val job: Job)
    class Busy : IllegalStateException("A run is already active in this session")

    /** What a run does when its Session already has one: fails with [Busy], or waits for the run before it. */
    enum class WhenBusy { Fail, WaitThenStart }

    enum class Kind { User, Child, Routine, Workflow, Report, Wake, Task }

    internal val activityState = MutableStateFlow(RunActivity())
    val activity: StateFlow<RunActivity> get() = activityState

    /** The Server is shutting down, so no run starts. */
    class ShutDown : IllegalStateException("Runs are shut down")

    /** The Session's runner was evicted while a start waited on it; the start asks for the Session's current runner. */
    internal class Evicted : IllegalStateException("Runner was evicted")

    /** The run was stopped before its input was logged, so nothing ran; its onDone has been called. */
    class StoppedBeforeStart : IllegalStateException("Stopped before it started")

    /** Each Session's runner, created on first use; the lock also guards [closed], so closing an Agent and reserving a Session are one step. */
    private val runners = ConcurrentMutableMap<SessionId, SessionRunner>()

    /** The Routine behind each active run a Routine started, by Session. */
    internal val routines = ConcurrentMutableMap<SessionId, RoutineRef>()
    /** Agents that can't start runs, e.g. while being deleted. */
    private val closed = mutableSetOf<AgentId>()
    private var shut = false

    internal val isShut get() = runners.block { shut }

    internal fun runner(sessionId: SessionId): SessionRunner = runners.block { it.getOrPut(sessionId) { SessionRunner(sessionId, this) } }

    /** Runs [block], which reserves [runner]'s Session for [agent], unless [agent] is being deleted or [runner] was evicted. */
    internal fun <T> reserving(runner: SessionRunner, agent: AgentId, block: () -> T): T = runners.block {
        if (shut) throw ShutDown()
        check(agent !in closed) { "Agent '$agent' is being deleted" }
        if (it[runner.sessionId] !== runner) throw Evicted()
        block()
    }

    /** Stops [agent] from starting runs, unless one of [sessionIds] has a run going; returns whether it closed. */
    fun close(agent: Agent, sessionIds: Collection<SessionId>): Boolean = runners.block { runners ->
        sessionIds.none { runners[it]?.active == true }.also { if (it) closed += agent.id }
    }

    fun reopen(agentId: AgentId) = runners.block { closed -= agentId }

    /** Whether any of [sessionIds] has a run going. */
    fun anyActive(sessionIds: Collection<SessionId>) = sessionIds.any(::isActive)

    fun isActive(sessionId: SessionId) = runners.block { it[sessionId]?.active == true }

    /** The Routine that started the active run in [sessionId]; null for the user's runs. */
    fun routine(sessionId: SessionId): RoutineRef? = routines[sessionId]

    /**
     * Waits, for up to 30 seconds, until a run in [sessionId] that has ended finishes its cleanup, so a send made once
     * the Session shows idle starts after it rather than being refused. Returns at once inside that run's own cleanup.
     */
    suspend fun awaitEnded(sessionId: SessionId) = runner(sessionId).awaitEnded()

    /** Told when [awaitEnded] starts waiting, for tests. */
    internal var awaitingEnd: (SessionId) -> Unit = {}

    /**
     * Starts a run of [input] in [sessionId], or fails when one is already active there. [onEvent] sees every event of the
     * run; [onDone] runs once it ends, [stopped] or not, while the Session is still reserved, in the caller's coroutine
     * when the run is stopped before it starts, so it must not wait on a lock the caller holds. [reserved] runs once the
     * Session is reserved, before the run is set up. The run's start and input are logged before this returns, so an
     * acknowledged send is never lost to a Stop. [onInterrupted] runs before [onDone] when [stopAll], not a Stop, ended
     * the run before its prompt reached the model, so the caller may deliver that input again. [steering] is what the run drains at its
     * safe points; it never waits on the runner. The run's end is the sealed terminal's outcome and usage, then its observers, then its client terminal.
     */
    suspend fun start(
        agent: Agent,
        sessionId: SessionId,
        input: ExecutionInput,
        queued: Boolean = false,
        kind: Kind = Kind.User,
        reserved: suspend () -> Unit = {},
        commit: suspend (suspend () -> Unit) -> Unit = { it() },
        onEvent: suspend (AgentEvent) -> Unit = {},
        onDone: suspend (stopped: Boolean) -> Unit = {},
        onInterrupted: suspend (RunId) -> Unit = {},
        steering: (suspend () -> List<SessionEntry>)? = null,
    ): Run =
        admit(sessionId, Admission(agent, input, if (queued) WhenBusy.WaitThenStart else WhenBusy.Fail, kind, reserved, commit, onEvent, onDone, onInterrupted, steering))

    /** Asks [sessionId]'s runner to run [admission], or to fail it with [Busy]; see [start] for what the callbacks see. */
    internal suspend fun admit(sessionId: SessionId, admission: Admission): Run {
        while (true) {
            try { return runner(sessionId).admit(admission) } catch (_: Evicted) { continue }
        }
    }

    fun stop(sessionId: SessionId) { runners.block { it[sessionId] }?.stop() }

    fun sessions(): Set<SessionId> = runners.block { all -> all.filterValues { it.active }.keys.toSet() }

    /** Waits for the active run in [sessionId], if any. */
    suspend fun join(sessionId: SessionId) = runners.block { it[sessionId] }?.join()

    /** Refuses new runs, then stops every run, so none starts between choosing the runs to stop and stopping them. */
    suspend fun shutdown() {
        runners.block { shut = true }
        stopAll()
        runners.block { all -> all.values.mapNotNull(SessionRunner::retire) }.joinAll()
    }

    /** Drops [sessionId]'s runner once it has nothing active, queued or pumping, e.g. when the Session is deleted. */
    internal fun evict(sessionId: SessionId) { runners.block { all -> if (all[sessionId]?.idle == true) all.remove(sessionId)?.retire() } }

    /** Stops every run but those in [except], and waits for the stopped ones to save their partial output. */
    suspend fun stopAll(except: Set<SessionId> = emptySet()) {
        val all = runners.block { all -> all.filterKeys { it !in except }.values.toList() }
        all.mapNotNull { it.interrupt() }.joinAll()
    }

    /** The Sessions whose next queued message waited for readiness, cleared; deliver to them again. */
    internal fun unblock(): List<SessionId> = runners.block { all -> all.filterValues { it.blocked }.keys.toList() }.also { ids -> ids.forEach { runner(it).blocked = false } }

    /** The delivery lane: one delivery step, send or stop at a time, until admission moves into each runner (ADR 0055, step 7). */
    private val lane = Mutex()

    /** [block] under the delivery lane; a coroutine already holding it must not call this. */
    internal suspend fun <T> exclusive(block: suspend () -> T): T = lane.withLock { block() }

    /** Marks a coroutine that holds the delivery lane while it starts a run. */
    internal object Delivering : AbstractCoroutineContextElement(Key) {
        object Key : CoroutineContext.Key<Delivering>
    }

    /**
     * [block] under the delivery lane, unless this coroutine holds it already: a run stopped while set up ends inside the delivery
     * that started it, where its observers may stop, wake or forget Sessions (SubAgents' cancelChildren stops the children).
     */
    internal suspend fun <T> delivering(block: suspend () -> T): T =
        if (currentCoroutineContext()[Delivering.Key] != null) block() else lane.withLock { block() }
}

/** Removes [key] only while it still maps to [value]. */
internal fun <K, V> ConcurrentMutableMap<K, V>.removeExact(key: K, value: V) = block { map -> (map[key] == value).also { if (it) map.remove(key) } }
