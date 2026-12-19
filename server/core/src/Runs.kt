package kinuvo.server

import co.touchlab.stately.collections.ConcurrentMutableMap
import kinuvo.harness.Agent
import kinuvo.harness.BUILT_IN_HARNESS
import kinuvo.harness.builtInRegistration
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionSink
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.server.execution.RunnerTurn
import kinuvo.harness.RunKind
import kinuvo.harness.admission
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunEndOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.async
import kinuvo.harness.ExecutionSession
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.withTimeoutOrNull
import kinuvo.sources.IdSource

private val logger = KotlinLogging.logger("kinuvo.runs")

/** How many runs are going and how many events they've produced, e.g. for a host keeping them alive in the background. */
data class RunActivity(val runs: Int = 0, val steps: Long = 0)

/** The active runs, at most one per Session. They belong to the server: they outlive the client that started them. */
class Runs(private val log: SessionLog, private val scope: CoroutineScope, private val factory: ExecutionFactory, private val ids: IdSource, private val observers: RunObservers = RunObservers()) {
    class Run(val id: RunId, val job: Job)
    class Busy : IllegalStateException("A run is already active in this session")

    enum class Kind { User, Child, Routine, Workflow, Report, Wake, Task }

    val activity: StateFlow<RunActivity>
        field = MutableStateFlow(RunActivity())

    /** The run was stopped before its input was logged, so nothing ran; its onDone has been called. */
    class StoppedBeforeStart : IllegalStateException("Stopped before it started")

    /**
     * One run's handle from its reservation through its cleanup, changed under [active]'s lock: a cancel stops its
     * admission or its run, whichever comes, and [done] completes once its cleanup is over.
     */
    private class Slot {
        val done = Job()
        var cancelled = false
        /** [stopAll], not a Stop of its own, cancelled it. */
        var interrupted = false
        /** Its run has ended, so clients see the Session idle, and only its cleanup is left. */
        var ending = false
        /** Its setup while that runs, then its run. */
        var job: Job? = null
        fun cancel() { cancelled = true; job?.cancel() }
    }

    private val active = ConcurrentMutableMap<SessionId, Slot>()

    /** The Routine behind each active run a Routine started, by Session. */
    private val routines = ConcurrentMutableMap<SessionId, RoutineRef>()
    /** Agents that can't start runs, e.g. while being deleted. */
    private val closed = mutableSetOf<AgentId>()

    /** Stops [agent] from starting runs, unless one of [sessionIds] has a run going; returns whether it closed. */
    fun close(agent: Agent, sessionIds: Collection<SessionId>): Boolean = active.block { runs ->
        sessionIds.none(runs::containsKey).also { if (it) closed += agent.id }
    }

    fun reopen(agentId: AgentId) = active.block { closed -= agentId }

    /** Whether any of [sessionIds] has a run going. */
    fun anyActive(sessionIds: Collection<SessionId>) = sessionIds.any(active::containsKey)

    fun isActive(sessionId: SessionId) = active.containsKey(sessionId)

    /** The Routine that started the active run in [sessionId]; null for the user's runs. */
    fun routine(sessionId: SessionId): RoutineRef? = routines[sessionId]

    /**
     * Waits, for up to [ENDING_WAIT], until a run in [sessionId] that has ended finishes its cleanup, so a send made once
     * the Session shows idle starts after it rather than being refused. Returns at once inside that run's own cleanup.
     */
    suspend fun awaitEnded(sessionId: SessionId) {
        if (currentCoroutineContext()[EndingRun]?.sessionId == sessionId) return
        withTimeoutOrNull(ENDING_WAIT) {
            while (true) {
                val ending = active.block { it[sessionId]?.takeIf(Slot::ending) } ?: break
                awaitingEnd(sessionId)
                ending.done.join()
            }
        }
    }

    /** Told when [awaitEnded] starts waiting, for tests. */
    internal var awaitingEnd: (SessionId) -> Unit = {}

    private class EndingRun(val sessionId: SessionId) : AbstractCoroutineContextElement(EndingRun) {
        companion object Key : CoroutineContext.Key<EndingRun>
    }

    /**
     * Starts a run of [input] in [sessionId], or fails when one is already active there. [onEvent] sees every event of the
     * run; [onDone] runs once it ends, [stopped] or not, while the Session is still reserved, in the caller's coroutine
     * when the run is stopped before it starts, so it must not wait on a lock the caller holds. [reserved] runs once the
     * Session is reserved, before the run is set up. The run's start and input are logged before this returns, so an
     * acknowledged send is never lost to a Stop. [onInterrupted] runs before [onDone] when [stopAll], not a Stop, ended
     * the run before its prompt reached the model, so the caller may deliver that input again.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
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
    ): Run {
        if (!queued) awaitEnded(sessionId)
        // Reserve the Session before anything suspends, so two sends can't both start a run in it.
        val reservation = Slot()
        while (true) {
            val previous = active.block { runs ->
                check(agent.id !in closed) { "Agent '${agent.id}' is being deleted" }
                val previous = runs[sessionId]
                if (!queued && previous != null) throw Busy()
                if (previous == null) runs[sessionId] = reservation
                previous
            }
            if (previous == null) break
            previous.done.join()
        }
        // Counted from the reservation, while the session is still being opened; completing it releases the count once.
        val counted = Job().also { activity.update { a -> a.copy(runs = a.runs + 1) } }
        counted.invokeOnCompletion { activity.update { a -> a.copy(runs = a.runs - 1) } }
        var ports: RunnerTurn? = null
        var opened: ExecutionSession? = null
        var notified = false
        try {
            var error: String? = null
            val sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {
                    if (event is AgentEvent.RunError) error = event.message
                    // Before it's logged: once a client sees the Session idle, its next send waits out this cleanup.
                    if (event is AgentEvent.RunFinished || event is AgentEvent.RunError) active.block { reservation.ending = true }
                    onEvent(event); log.publish(agent.id, sessionId, event); activity.update { a -> a.copy(steps = a.steps + 1) }
                }
                override suspend fun commit(entries: List<SessionEntry>) { log.appendAll(agent.id, sessionId, entries) }
            }
            val runId = input.runId ?: RunId(ids.next())
            val turn = RunnerTurn(runId) { entries -> log.appendAll(agent.id, sessionId, entries) }.also { ports = it }
            val binding = SessionBinding.of(sessionId, sink, turn.events, turn.store, scope)
            // Setup runs under the handle, so a Stop meanwhile cancels it rather than waiting it out.
            try {
                supervisorScope {
                    val setup = async(start = CoroutineStart.LAZY) {
                        notified = true
                        observers.started(agent.id, sessionId, kind)
                        reserved()
                        opened = factory.open(BUILT_IN_HARNESS, builtInRegistration(agent), binding)
                    }
                    active.block { reservation.job = setup; if (reservation.cancelled) setup.cancel() }
                    setup.await()
                }
            } catch (e: CancellationException) {
                // Only a Stop makes it a run stopped before it started; any other cancellation, e.g. a timeout, is the caller's.
                currentCoroutineContext().ensureActive()
                if (!active.block { reservation.cancelled }) throw e
            }
            val session = opened
            val admitted = session != null && withContext(NonCancellable) {
                if (active.block { reservation.cancelled }) return@withContext false
                val model = log.storedSettings(agent.id, sessionId).model ?: agent.config.model
                log.appendCommitted(agent.id, sessionId, listOf(SessionEntry.RunStarted(runId.value, kind.name.lowercase(), BUILT_IN_HARNESS.id, model = model)) + input.admission(), commit)
                log.meterRun(sessionId)
                true
            }
            val installed = CompletableDeferred<Unit>()
            val job = if (admitted && session != null) {
                (input.kind as? RunKind.Routine)?.let { routines[sessionId] = it.turn.ref }
                // Cancellation before dispatch must still enter the cleanup block.
                scope.launch(start = CoroutineStart.ATOMIC) {
                    var stopped = false
                    var setupFailed = false
                    var setupError: Exception? = null
                    var failure: Throwable? = null
                    var composed = false
                    val began = TimeSource.Monotonic.markNow()
                    logger.info { "run.start session=${sessionId.value} agent=${agent.id.value} run=${runId.value}" }
                    try {
                        // Not before the handle holds this job, so a Stop that came meanwhile has been applied.
                        installed.await()
                        ensureActive()
                        session.submit(input.copy(runId = runId, admitted = true, onComposed = { composed = true }, onSetupFailure = input.onSetupFailure?.let { failed ->
                            { error ->
                                setupFailed = true
                                setupError = error
                                failed(error)
                            }
                        }), SteeringSource.None)
                    } catch (e: CancellationException) {
                        stopped = true
                        throw e
                    } catch (e: Throwable) {
                        failure = e
                        throw e
                    } finally {
                        val took = began.elapsedNow().inWholeMilliseconds
                        if (failure != null) logger.warn { "run.failed session=${sessionId.value} run=${runId.value} duration=${took}ms error=${failure::class.simpleName}: ${failure.message?.take(200)}" }
                        else logger.info { "run.finish session=${sessionId.value} run=${runId.value} stopped=$stopped duration=${took}ms" }
                        active.block { reservation.ending = true }
                        // The Session stays reserved until all of this is done, so the next run never overlaps it.
                        withContext(NonCancellable + EndingRun(sessionId)) {
                            try { session.close() } finally {
                                runCatching {
                                    val outcome = when {
                                        stopped -> RunEndOutcome.Cancelled
                                        failure != null || error != null || setupFailed -> RunEndOutcome.Failed(error ?: (failure ?: setupError)?.message ?: "Run failed")
                                        else -> RunEndOutcome.Completed
                                    }
                                    turn.seal(outcome)
                                    log.appendAll(agent.id, sessionId, listOf(SessionEntry.RunEnded(runId.value, outcome, log.meteredRun(sessionId))))
                                }.onFailure { logger.warn { "run.end.unsaved session=${sessionId.value} run=${runId.value}: ${it.message}" } }
                                try {
                                    if (stopped) {
                                        if (log.completion(sessionId) != AgentEvent.RunFinished(runId, cancelled = true))
                                            sink.publish(AgentEvent.RunFinished(runId, cancelled = true))
                                        observers.cancelled(sessionId)
                                    }
                                    if (!setupFailed || stopped) observers.ended(agent.id, sessionId, stopped, (log.completion(sessionId) as? AgentEvent.RunError)?.message)
                                } finally {
                                    try { if (stopped && !composed && active.block { reservation.interrupted }) onInterrupted(runId) }
                                    finally { onDone(stopped) }
                                }
                            }
                        }
                    }
                }.also { job ->
                    // A cancel that came after the admission check stops the run, which still ends through its cleanup.
                    active.block { reservation.job = job; if (reservation.cancelled) job.cancel() }
                    installed.complete(Unit)
                    job.invokeOnCompletion { routines.remove(sessionId); active.removeExact(sessionId, reservation); counted.complete(); reservation.done.complete() }
                }
            } else withContext(NonCancellable) {
                val closing = opened.also { opened = null }
                try { closing?.close() } finally {
                    try {
                        turn.seal(RunEndOutcome.Cancelled)
                        sink.publish(AgentEvent.RunFinished(runId, cancelled = true))
                        if (notified) {
                            observers.cancelled(sessionId)
                            observers.ended(agent.id, sessionId, true, (log.completion(sessionId) as? AgentEvent.RunError)?.message)
                        }
                    } finally { onDone(true) }
                }
                throw StoppedBeforeStart()
            }
            return Run(runId, job)
        } catch (e: Throwable) {
            // E.g. the admission write failed: the opened session is closed before the handle completes.
            val closing = opened.also { opened = null }
            withContext(NonCancellable) {
                ports?.seal(RunEndOutcome.Failed(e.message ?: "Run failed"))
                if (closing != null) runCatching { closing.close() }
            }
            active.removeExact(sessionId, reservation)
            counted.complete()
            reservation.done.complete()
            throw e
        }
    }

    fun stop(sessionId: SessionId) = active.block { it[sessionId]?.cancel() }

    fun sessions(): Set<SessionId> = active.block { it.keys.toSet() }

    /** Waits for the active run in [sessionId], if any. */
    suspend fun join(sessionId: SessionId) = active[sessionId]?.done?.join()

    /** Stops every run but those in [except], and waits for the stopped ones to save their partial output. */
    suspend fun stopAll(except: Set<SessionId> = emptySet()) {
        // Cancelled under the lock, so no run's admission slips between choosing it and stopping it.
        val all = active.block { runs ->
            runs.filterKeys { id -> id !in except }.values.onEach { run -> if (!run.cancelled) run.interrupted = true; run.cancel() }.map { it.done }
        }
        all.joinAll()
    }
}

private val ENDING_WAIT = 30.seconds

/** Removes [key] only while it still maps to [value]. */
internal fun <K, V> ConcurrentMutableMap<K, V>.removeExact(key: K, value: V) = block { map -> (map[key] == value).also { if (it) map.remove(key) } }
