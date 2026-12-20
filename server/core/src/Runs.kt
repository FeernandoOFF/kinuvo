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
import kinuvo.server.execution.InboxJournal
import kinuvo.server.execution.NoInboxJournal
import kinuvo.server.execution.RemotePort
import kinuvo.server.execution.SessionRunner
import kinuvo.sources.IdSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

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
    internal val journal: InboxJournal = NoInboxJournal,
    /** How long a turn the harness started itself may go without an event before it ends as Lost. */
    internal val harnessIdle: Duration = 10.minutes,
    /** The Session's atomic Remote checkpoint for [Agent]'s harness, when the host has one. */
    internal val remote: (Agent, SessionId) -> RemotePort? = { _, _ -> null },
    /** How long each step of draining a stopped or replaced external run waits for its harness (cancel, its reported end, a second cancel). A harness that reports nothing holds the Session for up to three times this. */
    internal val drainTimeout: Duration = 10.seconds,
    /** How long deleting a Session waits for its Stop before discarding the connection anyway. */
    internal val deleteStopTimeout: Duration = 1.seconds,
    /** How long a graceful stop waits for an external harness to end its cancelled turn, before the run is sealed as interrupted. */
    internal val grace: Duration = 5.seconds,
) {
    class Run(val id: RunId, val job: Job)
    class Busy : IllegalStateException("A run is already active in this session")

    /** What a run does when its Session already has one: fails with [Busy], or waits for the run before it. */
    enum class WhenBusy { Fail, WaitThenStart }

    enum class Kind { User, Child, Routine, Workflow, Report, Wake, Task, Harness }

    internal val activityState = MutableStateFlow(RunActivity())
    val activity: StateFlow<RunActivity> get() = activityState

    /** The Server is shutting down, so no run starts. */
    class ShutDown : IllegalStateException("Runs are shut down")

    /** The Session's runner was evicted while a start waited on it; the start asks for the Session's current runner. */
    internal class Evicted : IllegalStateException("Runner was evicted")

    /** A Stop came after the caller took the input it admits, so nothing ran and the input stays where it was. */
    class StopRaced : IllegalStateException("Stopped before it was admitted")

    /** The run was stopped before its input was logged, so nothing ran; its onDone has been called. */
    class StoppedBeforeStart : IllegalStateException("Stopped before it started")

    /** The Session was deleted, so its runner is never created again. */
    class Deleted : IllegalStateException("Session was deleted")

    /** Each Session's runner, created on first use; the lock also guards [closed] and [deleted], so closing an Agent and reserving a Session are one step. */
    private val runners = ConcurrentMutableMap<SessionId, SessionRunner>()
    private val deleted = mutableSetOf<SessionId>()

    /** The Routine behind each active run a Routine started, by Session. */
    internal val routines = ConcurrentMutableMap<SessionId, RoutineRef>()
    /** Agents that can't start runs, e.g. while being deleted. */
    private val closed = mutableSetOf<AgentId>()
    private var shut = false

    internal val isShut get() = runners.block { shut }

    /** [sessionId]'s runner; a deleted Session's is never created again, though a busy one still serves its own cleanup. */
    internal fun runner(sessionId: SessionId): SessionRunner = runnerUnlessDeleted(sessionId) ?: throw Deleted()

    /** [runner], or null when [sessionId] was deleted and its runner is gone. */
    internal fun runnerUnlessDeleted(sessionId: SessionId): SessionRunner? = runners.block {
        it[sessionId] ?: if (sessionId in deleted) null else SessionRunner(sessionId, this).also { runner -> it[sessionId] = runner }
    }

    /** [sessionId]'s runner if one exists; never creates it. */
    internal fun runnerOrNull(sessionId: SessionId): SessionRunner? = runners.block { it[sessionId] }

    internal fun isDeleted(sessionId: SessionId) = runners.block { sessionId in deleted }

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
    suspend fun awaitEnded(sessionId: SessionId) = runnerOrNull(sessionId)?.awaitEnded()

    /** Told when [awaitEnded] starts waiting, for tests. */
    internal var awaitingEnd: (SessionId) -> Unit = {}

    /**
     * Asks [sessionId]'s runner to run [admission], or to fail it with [Busy]. [Admission.onEvent] sees every event of the
     * run; [Admission.onDone] runs once it ends, stopped or not, while the Session is still reserved, in the caller's coroutine
     * when the run is stopped before it starts, so it must not wait on a lock the caller holds. [Admission.reserved] runs once the
     * Session is reserved, before the run is set up. The run's start and input are logged before this returns, so an
     * acknowledged send is never lost to a Stop. [Admission.onInterrupted] runs before [Admission.onDone] when [stopAll], not a Stop, ended
     * the run before its prompt reached the model, so the caller may deliver that input again. [Admission.steering] is what the run drains at its
     * safe points; it never waits on the runner. The run's end is the sealed terminal's outcome and usage, then its observers, then its client terminal.
     */
    internal suspend fun admit(sessionId: SessionId, admission: Admission): Run {
        while (true) {
            try { return runner(sessionId).admit(admission) } catch (_: Evicted) { continue }
        }
    }

    fun stop(sessionId: SessionId) { runners.block { it[sessionId] }?.stop() }

    fun sessions(): Set<SessionId> = runners.block { all -> all.filterValues { it.active }.keys.toSet() }

    /** Waits for the active run in [sessionId], if any. */
    suspend fun join(sessionId: SessionId) = runners.block { it[sessionId] }?.join()

    /**
     * Refuses new runs, then stops every run, so none starts between choosing the runs to stop and stopping them. An external harness gets [grace]
     * to end its turn Cancelled; a run it doesn't end is sealed Failed("interrupted"). A Remote Server's run isn't cancelled: its connection is
     * lost and the run goes on at its source.
     */
    suspend fun shutdown() {
        val remote = runners.block { all -> shut = true; all.filterValues { it.isRemote }.keys.toSet() }
        stopAll(except = remote)
        coroutineScope { remote.forEach { launch { runnerOrNull(it)?.discard() } } }
        runners.block { all -> all.values.mapNotNull(SessionRunner::retire) }.joinAll()
    }

    /** Refuses [sessionId]'s runner from now on, e.g. a late report, then drops it as [evict] does. */
    internal fun delete(sessionId: SessionId) {
        runners.block { deleted += sessionId }
        evict(sessionId)
    }

    /** Drops [sessionId]'s runner once it has nothing active, queued or pumping, e.g. when the Session is deleted; a busy one goes as soon as it is idle. */
    internal fun evict(sessionId: SessionId, only: SessionRunner? = null) {
        runners.block { all ->
            val runner = all[sessionId]?.takeIf { only == null || it === only } ?: return@block
            runner.evicting = true
            if (runner.idle) all.remove(sessionId)?.retire()
        }
    }

    /** Stops every run but those in [except], and waits for the stopped ones to save their partial output. */
    suspend fun stopAll(except: Set<SessionId> = emptySet()) {
        val all = runners.block { all -> all.filterKeys { it !in except }.values.toList() }
        all.mapNotNull { it.interrupt() }.joinAll()
    }

    /** The Sessions whose next queued message waited for readiness, cleared; deliver to them again. */
    internal fun unblock(): List<SessionId> = runners.block { all -> all.filterValues { it.blocked }.keys.toList() }.also { ids -> ids.forEach { runnerOrNull(it)?.blocked = false } }
}

/** Removes [key] only while it still maps to [value]. */
internal fun <K, V> ConcurrentMutableMap<K, V>.removeExact(key: K, value: V) = block { map -> (map[key] == value).also { if (it) map.remove(key) } }
