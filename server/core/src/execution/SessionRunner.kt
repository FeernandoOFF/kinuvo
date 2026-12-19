package kinuvo.server.execution

import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.harness.Agent
import kinuvo.harness.BUILT_IN_HARNESS
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessEvent
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.harness.RemoteCommit
import kinuvo.harness.RemoteCursor
import kinuvo.harness.HarnessSink
import kinuvo.harness.RunStore
import kinuvo.harness.RunKind
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.harness.admission
import kinuvo.harness.builtInRegistration
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.QueuedMessage
import kinuvo.protocol.session.SendParams
import kinuvo.server.SubAgentWake
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.Runs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.Volatile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger("kinuvo.runs")

/** What a Session's runner is asked to run: one turn and how it reacts to a Session that is busy. */
internal class Admission(
    val agent: Agent,
    val input: ExecutionInput,
    val busy: Runs.WhenBusy = Runs.WhenBusy.Fail,
    val kind: Runs.Kind = Runs.Kind.User,
    val reserved: suspend () -> Unit = {},
    val commit: suspend (suspend () -> Unit) -> Unit = { it() },
    val onEvent: suspend (AgentEvent) -> Unit = {},
    val onDone: suspend (stopped: Boolean) -> Unit = {},
    val onInterrupted: suspend (RunId) -> Unit = {},
    val steering: (suspend () -> List<SessionEntry>)? = null,
    /** The runner's [SessionRunner.stops] when the caller took its input; a Stop since then refuses the admission with [Runs.StopRaced]. */
    val stops: Long? = null,
)

/** A built-in run waiting in the inbox: [params] is what a client sent, for the journal; null for runs the Server starts itself. */
internal data class Pending(val agent: Agent, val session: SessionId, val input: ExecutionInput, val message: QueuedMessage, val onEvent: suspend (AgentEvent) -> Unit, val kind: Runs.Kind, val unsteered: (suspend () -> Unit)? = null, val params: SendParams? = null)

/** A Sub-agent report waiting for its parent's run to end. */
internal class ChildReport(val agent: Agent, val take: suspend () -> SubAgentWake?, val restore: suspend (SubAgentWake, Exception?) -> Boolean)

/** What a [SessionRunner]'s delivery pump asks of the queue it delivers; every call but [step] and [ready] is quick. */
internal interface Delivery {
    val closing: Boolean
    val retry: DeliveryRetry
    /** Returns once the Session has no open interaction. */
    suspend fun ready(session: SessionId)
    /** One delivery, under the runner's lane: takes the next wake or queued message and starts its run; false when nothing started. */
    suspend fun step(session: SessionId): Boolean
    fun closed(session: SessionId): Boolean
    suspend fun stalled(session: SessionId, error: Exception)
    /** Whether something still waits for a pump, e.g. a wake, a claim or a queued message. */
    fun pending(session: SessionId): Boolean
}

/**
 * The actor of one Session's built-in runs (ADR 0049, 5b-1): admission, Stop, run reservation and its cleanup, the run's ports and its
 * terminal, and the pump that delivers queued messages and wakes. Its mailbox serializes state transitions; a handler is a plain function,
 * so it can't suspend. What suspends (open, submit, observers, prepare) runs in jobs the runner owns, or in its caller, and posts back.
 */
internal class SessionRunner(val sessionId: SessionId, private val runs: Runs) {
    /** One run's handle from its reservation through its cleanup; its flags change only in handlers. */
    class Slot {
        val done = Job()
        @Volatile var cancelled = false; internal set
        /** [stopAll], not a Stop of its own, cancelled it. */
        @Volatile var interrupted = false; internal set
        /** Its run has ended, so clients see the Session idle, and only its cleanup is left. */
        @Volatile var ending = false; internal set
        /** Its setup while that runs, then its run. */
        @Volatile var job: Job? = null; internal set
        internal fun cancel() { cancelled = true; job?.cancel() }
    }

    private sealed interface Command {
        class Reserve(val agent: Agent, val busy: Runs.WhenBusy, val stops: Long?, val reply: CompletableDeferred<Slot>) : Command
        class Withdraw(val reply: CompletableDeferred<Slot>) : Command
        class Bind(val slot: Slot, val job: Job, val reply: CompletableDeferred<Boolean>) : Command
        class Cancel(val interrupted: Boolean, val reply: CompletableDeferred<Job?>?) : Command
        class Ending(val slot: Slot) : Command
        class Release(val slot: Slot) : Command
        class Probe(val block: () -> Unit) : Command
    }

    /** What waits to reach this Session's harness. It lives and dies with the runner, which only a deleted Session evicts. */
    internal val inbox = RunInbox<Pending, ChildReport>(runs.journal)

    /**
     * One delivery step, send or cleanup at a time. Nothing holding it waits for another runner's lane: Stop and a child's report to its
     * parent take none, so a parent stopping its children and a child reporting to its parent never wait on each other.
     */
    private val lane = Mutex()

    /** Counts Stops, so an admission whose input was taken before one is refused, not run after it. Changes only in handlers. */
    @Volatile var stops = 0L; private set

    /** The lanes this coroutine holds, so its own cleanup, run inside a delivery that started it, doesn't wait on itself. */
    private class LanesHeld(val sessions: Set<SessionId>) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<LanesHeld>
    }

    /** [block] under the lane; a coroutine already holding it must use [delivering]. */
    suspend fun <T> exclusive(block: suspend () -> T): T = lane.withLock {
        withContext(LanesHeld(currentCoroutineContext()[LanesHeld.Key]?.sessions.orEmpty() + sessionId)) { block() }
    }

    /**
     * [block] under the lane, unless this coroutine holds it already: a run stopped while set up ends inside the delivery that started it,
     * where its observers may stop, wake or forget Sessions.
     */
    suspend fun <T> delivering(block: suspend () -> T): T =
        if (currentCoroutineContext()[LanesHeld.Key]?.sessions?.contains(sessionId) == true) block() else exclusive(block)

    private val mailbox = Lock()
    private val pending = ArrayDeque<Command>()
    private var draining = false

    @Volatile private var slot: Slot? = null

    /** The ports of the run holding the reservation; runs never overlap, so the Session's one opened session reports to this run alone. */
    private class TurnPorts(val turn: RunnerTurn, val sink: ExecutionSink)
    @Volatile private var ports: TurnPorts? = null
    /** The Session's built-in session, opened by its first run and closed when the runner retires; each turn resolves its own resources. */
    @Volatile private var shared: ExecutionSession? = null

    private val binding by lazy {
        val sink = object : ExecutionSink {
            override suspend fun publish(event: AgentEvent) {
                if (event is AgentEvent.InteractionResolved) endedLock.withLock { unadopted -= event.id }
                val current = ports
                if (current != null) current.sink.publish(event)
                // A harness raises these between runs too, e.g. an approval of a turn it started that waits to be adopted.
                else if (event is AgentEvent.ExecutionPhaseChanged || event is AgentEvent.InteractionRequested || event is AgentEvent.InteractionResolved) {
                    if (event is AgentEvent.InteractionRequested) endedLock.withLock { unadopted += event.interaction.id }
                    harnessAgent?.let { runs.log.publish(it.id, sessionId, event) }
                }
            }
            override suspend fun commit(entries: List<SessionEntry>) { checkNotNull(ports) { "No run is active" }.sink.commit(entries) }
        }
        val events = HarnessSink { event ->
            routing.withLock {
                val held = held(event)
                if (event is HarnessEvent.TurnStarted && event.runId == null) adopting(event.local)
                else if (held.isNotEmpty() && event !is HarnessEvent.Lost) held.single().events.addLast(event)
                else {
                    if (event is HarnessEvent.Lost) awaitingTurns().forEach { it.events.addLast(event) }
                    if (event is HarnessEvent.Commit && (event.runId == null || ports == null)) {
                        // A write of the Session's, e.g. a Notice the harness raised between turns, or the tail of a run that has ended.
                        if (!event.written && !runs.isDeleted(sessionId)) harnessAgent?.let { runs.log.appendAll(it.id, sessionId, event.entries) }
                    } else ports?.turn?.events?.emit(event)
                }
            }
        }
        val store = object : RunStore {
            override suspend fun append(id: RunId, entries: List<SessionEntry>) {
                awaitingTurn(id)?.adopted?.await()
                (ports ?: error("Revoked run port")).turn.store.append(id, entries)
            }
            override suspend fun remoteCursor() = harnessAgent?.let { runs.remote(it, sessionId) }?.cursor?.invoke()
            override suspend fun commitRemote(commits: List<RemoteCommit>, cursor: RemoteCursor) {
                val gone = endedLock.withLock { endedRuns.toSet() }
                val kept = if (gone.isEmpty()) commits else commits.map { c -> c.copy(entries = c.entries.filterNot { it is SessionEntry.RunEnded && it.runId in gone }) }
                val turn = ports?.turn
                if (turn != null) turn.store.commitRemote(kept, cursor)
                else if (!runs.isDeleted(sessionId)) (checkNotNull(harnessAgent?.let { runs.remote(it, sessionId) }) { "This host does not support atomic Remote checkpoints" }).commit(kept, cursor)
            }
        }
        SessionBinding.of(sessionId, sink, events, store, runs.scope)
    }

    private val waiting = ArrayDeque<Command.Reserve>()

    /** A turn the harness started by itself that waits for the Session to be free: its events are kept in order until it is adopted. */
    private class Awaiting(val local: RunId?) {
        val events = ArrayDeque<HarnessEvent>()
        val adopted = CompletableDeferred<Unit>()
    }
    private val awaiting = mutableListOf<Awaiting>()
    private val awaitingLock = Lock()
    /** Orders harness events against an adoption, so a held turn's events replay before any that follow. */
    private val routing = Mutex()

    private fun awaitingTurns() = awaitingLock.withLock { awaiting.toList() }
    private fun awaitingTurn(id: RunId) = awaitingLock.withLock { awaiting.firstOrNull { it.local == id } }
    private fun held(event: HarnessEvent): List<Awaiting> {
        val id = when (event) {
            is HarnessEvent.Output -> event.runId
            is HarnessEvent.Commit -> event.runId
            is HarnessEvent.TurnTerminal -> event.runId
            else -> null
        } ?: return emptyList()
        return listOfNotNull(awaitingTurn(id))
    }

    /** The Agent of the latest run, which a turn the harness starts by itself belongs to. */
    @Volatile private var harnessAgent: Agent? = null
    /** The connection [shared] was opened with, whose id a turn the harness starts by itself is recorded under. */
    @Volatile private var harness: HarnessConnection = BUILT_IN_HARNESS

    /** Runs the runner appended a RunEnded for, newest last, so a Remote checkpoint that arrives later can't end them again. */
    private val endedRuns = ArrayDeque<String>()
    private val endedLock = Lock()
    private fun ended(runId: RunId) = endedLock.withLock { endedRuns.addLast(runId.value); if (endedRuns.size > ENDED_RUNS) endedRuns.removeFirst() }

    /** Interactions a harness raised while no run held the Session, e.g. an approval for a turn waiting to be adopted. */
    private val unadopted = mutableSetOf<InteractionId>()

    val active get() = slot != null

    internal val idle get() = slot == null && pumping == null

    /** Its Session was evicted while it was busy, so [Runs.evict] runs again when its run and pump are done. Set once, never cleared. */
    @Volatile internal var evicting = false

    private fun post(command: Command) {
        mailbox.withLock { pending.addLast(command); if (draining) return; draining = true }
        while (true) {
            val next = mailbox.withLock { pending.removeFirstOrNull().also { if (it == null) draining = false } } ?: return
            try { handle(next) } catch (e: Throwable) { logger.error(e) { "Runner of Session $sessionId failed a command" } }
        }
    }

    private fun handle(command: Command) {
        when (command) {
            is Command.Reserve -> reserve(command)
            is Command.Withdraw -> {
                waiting.removeAll { it.reply === command.reply }
                if (command.reply.isCompleted && command.reply.getCompletionExceptionOrNull() == null) release(command.reply.getCompleted())
            }
            is Command.Bind -> {
                command.slot.job = command.job
                if (command.slot.cancelled) command.job.cancel()
                command.reply.complete(command.slot.cancelled)
            }
            is Command.Cancel -> {
                stops++
                val current = slot
                if (current != null) {
                    if (command.interrupted && !current.cancelled) current.interrupted = true
                    current.cancel()
                }
                command.reply?.complete(current?.done)
            }
            is Command.Ending -> command.slot.ending = true
            is Command.Release -> release(command.slot)
            is Command.Probe -> command.block()
        }
    }

    private fun reserve(command: Command.Reserve) {
        try {
            if (command.stops != null && command.stops != stops) throw Runs.StopRaced()
            val reserved = runs.reserving(this, command.agent.id) {
                when {
                    slot == null -> Slot().also { slot = it }
                    command.busy == Runs.WhenBusy.WaitThenStart -> null
                    else -> throw Runs.Busy()
                }
            }
            if (reserved == null) waiting.addLast(command) else command.reply.complete(reserved)
        } catch (e: Throwable) { command.reply.completeExceptionally(e) }
    }

    private fun release(released: Slot) {
        if (slot === released) {
            slot = null
            while (true) {
                val next = waiting.removeFirstOrNull() ?: break
                try { runs.reserving(this, next.agent.id) { Slot().also { slot = it } }.also { next.reply.complete(it) }; break }
                catch (e: Throwable) { next.reply.completeExceptionally(e) }
            }
        }
        released.done.complete()
        if (evicting) runs.evict(sessionId, this)
    }

    /** The reservation of this Session for [agent]; a caller that [busy] makes wait waits for the run before it. */
    private suspend fun reserve(agent: Agent, busy: Runs.WhenBusy, stops: Long?): Slot {
        val reply = CompletableDeferred<Slot>()
        post(Command.Reserve(agent, busy, stops, reply))
        try { return reply.await() }
        catch (e: CancellationException) {
            post(Command.Withdraw(reply))
            throw e
        }
    }

    /** Closes the Session's opened built-in session; a later run opens it again. Callers hold no reservation, e.g. once the runner is evicted. */
    internal fun retire(): Job? {
        val closing = shared ?: return null
        shared = null
        return runs.scope.launch { runCatching { closing.close() } }
    }

    /** Stops the run or its setup in flight; effective at once unless another coroutine is draining the mailbox, which applies it next. */
    fun stop() = post(Command.Cancel(false, null))

    /** A Stop: [pause] keeps queued input from starting, durably when it can, and the run in flight is cancelled whether or not it succeeded. */
    suspend fun stop(pause: suspend () -> Unit) {
        try { pause() } finally { stop() }
    }

    /** Stops the run for [stopAll], which returns what completes once its cleanup is over. */
    suspend fun interrupt(): Job? = CompletableDeferred<Job?>().also { post(Command.Cancel(true, it)) }.await()

    /** Waits for the active run, if any. */
    suspend fun join() { slot?.done?.join() }

    /** The slot of the run that has ended and has only its cleanup left. */
    private fun ending() = slot?.takeIf(Slot::ending)

    /** Waits, for up to [ENDING_WAIT], until a run that has ended finishes its cleanup. Returns at once inside that run's own cleanup. */
    suspend fun awaitEnded() {
        if (currentCoroutineContext()[EndingRun.Key]?.sessionId == sessionId) return
        withTimeoutOrNull(ENDING_WAIT) {
            while (true) {
                val ending = ending() ?: break
                runs.awaitingEnd(sessionId)
                ending.done.join()
            }
        }
    }

    private class EndingRun(val sessionId: SessionId) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<EndingRun>
    }

    internal fun probe(block: () -> Unit) = post(Command.Probe(block))

    /**
     * Runs [spec]'s input in this Session, or fails when one is active ([Runs.Busy]). The run's start and input are logged before this
     * returns, so an acknowledged send is never lost to a Stop; the sealed terminal's outcome and usage close it (see [Runs.admit]).
     */
    suspend fun admit(spec: Admission): Runs.Run {
        val agent = spec.agent
        val input = spec.input
        val kind = spec.kind
        if (spec.busy == Runs.WhenBusy.Fail) awaitEnded()
        val reservation = reserve(agent, spec.busy, spec.stops)
        harnessAgent = agent
        // Counted from the reservation, while the session is still being opened; completing it releases the count once.
        val counted = Job().also { runs.activityState.update { a -> a.copy(runs = a.runs + 1) } }
        counted.invokeOnCompletion { runs.activityState.update { a -> a.copy(runs = a.runs - 1) } }
        var current: RunnerTurn? = null
        var opened: ExecutionSession? = null
        var notified = false
        try {
            val runId = input.runId ?: RunId(runs.ids.next())
            val turn = RunnerTurn(runId, runs.remote(agent, sessionId), { runs.isDeleted(sessionId) }) { entries -> runs.log.appendAll(agent.id, sessionId, entries) }.also { current = it }
            suspend fun emit(event: AgentEvent) {
                spec.onEvent(event); runs.log.publish(agent.id, sessionId, event); runs.activityState.update { a -> a.copy(steps = a.steps + 1) }
            }
            val sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {
                    // The runner publishes the run's own end, after its RunEnded and observers.
                    if (event is AgentEvent.RunFinished && event.runId == runId || event is AgentEvent.RunError && event.runId == runId) return
                    emit(event)
                }
                override suspend fun commit(entries: List<SessionEntry>) { runs.log.appendAll(agent.id, sessionId, entries) }
            }
            ports = TurnPorts(turn, sink)
            // Setup runs under the handle, so a Stop meanwhile cancels it rather than waiting it out.
            try {
                supervisorScope {
                    val setup = async(start = CoroutineStart.LAZY) {
                        notified = true
                        runs.observers.started(agent.id, sessionId, kind)
                        spec.reserved()
                        opened = shared ?: runs.factory.open(harness, builtInRegistration(agent), binding).also { shared = it }
                    }
                    bind(reservation, setup)
                    setup.await()
                }
            } catch (e: CancellationException) {
                // Only a Stop makes it a run stopped before it started; any other cancellation, e.g. a timeout, is the caller's.
                currentCoroutineContext().ensureActive()
                if (!reservation.cancelled) throw e
            }
            val session = opened
            val admitted = session != null && withContext(NonCancellable) {
                if (reservation.cancelled) return@withContext false
                val model = runs.log.storedSettings(agent.id, sessionId).model ?: agent.config.model
                runs.log.appendCommitted(agent.id, sessionId, listOf(SessionEntry.RunStarted(runId.value, kind.name.lowercase(), harness.id, model = model)) + input.admission(), spec.commit)
                true
            }
            val installed = CompletableDeferred<Unit>()
            val job = if (admitted && session != null) {
                (input.kind as? RunKind.Routine)?.let { runs.routines[sessionId] = it.turn.ref }
                // Cancellation before dispatch must still enter the cleanup block.
                runs.scope.launch(start = CoroutineStart.ATOMIC) {
                    var stopped = false
                    var setupFailed = false
                    var setupError: Exception? = null
                    var failure: Throwable? = null
                    var composed = false
                    var finished = false
                    val began = TimeSource.Monotonic.markNow()
                    logger.info { "run.start session=${sessionId.value} agent=${agent.id.value} run=${runId.value}" }
                    try {
                        // Not before the handle holds this job, so a Stop that came meanwhile has been applied.
                        installed.await()
                        ensureActive()
                        val steering = SteeringSource { if (turn.revoked) emptyList() else spec.steering?.invoke().orEmpty() }
                        session.submit(input.copy(runId = runId, admitted = true, onComposed = { composed = true }, onSetupFailure = input.onSetupFailure?.let { failed ->
                            { error ->
                                setupFailed = true
                                setupError = error
                                // Clients see the Session idle from its cancelled finish, so cleanup is marked ending first.
                                post(Command.Ending(reservation))
                                // The caller reports the failure itself, so the run's cancelled finish goes out before it does.
                                withContext(NonCancellable) { emit(AgentEvent.RunFinished(runId, cancelled = true)) }
                                finished = true
                                failed(error)
                            }
                        }), steering)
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
                        post(Command.Ending(reservation))
                        // The Session stays reserved until all of this is done, so the next run never overlaps it.
                        withContext(NonCancellable + EndingRun(sessionId)) {
                            val fallback = failure?.let { RunEndOutcome.Failed(it.message ?: "Run failed") } ?: RunEndOutcome.Completed
                            var outcome: RunEndOutcome = if (stopped) RunEndOutcome.Cancelled else fallback
                            runCatching {
                                val sealed = turn.seal(fallback)
                                outcome = when {
                                    stopped -> RunEndOutcome.Cancelled
                                    setupFailed -> RunEndOutcome.Failed(setupError?.message ?: (sealed.outcome as? RunEndOutcome.Failed)?.message ?: "Run failed")
                                    else -> sealed.outcome
                                }
                                if (turn.needsEnd) runs.log.appendAll(agent.id, sessionId, listOf(SessionEntry.RunEnded(runId.value, outcome, sealed.usage)))
                                ended(runId)
                            }.also { ports = null }.onFailure { logger.warn { "run.end.unsaved session=${sessionId.value} run=${runId.value}: ${it.message}" } }
                            try {
                                try {
                                    if (stopped) runs.observers.cancelled(sessionId)
                                    if (!setupFailed || stopped) runs.observers.ended(agent.id, sessionId, stopped, (outcome as? RunEndOutcome.Failed)?.message)
                                } finally { if (!finished) emit(terminal(runId, outcome)) }
                            } finally {
                                try { if (stopped && !composed && reservation.interrupted) spec.onInterrupted(runId) }
                                finally { spec.onDone(stopped) }
                            }
                        }
                    }
                }.also { job ->
                    // A cancel that came after the admission check stops the run, which still ends through its cleanup.
                    bind(reservation, job)
                    installed.complete(Unit)
                    job.invokeOnCompletion { runs.routines.remove(sessionId); post(Command.Release(reservation)); counted.complete() }
                }
            } else withContext(NonCancellable) {
                post(Command.Ending(reservation))
                try {
                    turn.seal(RunEndOutcome.Cancelled)
                    ports = null
                    emit(terminal(runId, RunEndOutcome.Cancelled))
                    if (notified) {
                        runs.observers.cancelled(sessionId)
                        runs.observers.ended(agent.id, sessionId, true, null)
                    }
                } finally { spec.onDone(true) }
                throw Runs.StoppedBeforeStart()
            }
            return Runs.Run(runId, job)
        } catch (e: Throwable) {
            // E.g. the admission write failed: its ports are sealed before the handle completes.
            withContext(NonCancellable) {
                current?.seal(RunEndOutcome.Failed(e.message ?: "Run failed"))
                ports = null
            }
            post(Command.Release(reservation))
            counted.complete()
            throw e
        }
    }

    /**
     * Runs a turn the harness started by itself as a run of its own, kind [Runs.Kind.Harness], once the Session is free. It queues behind the
     * runs ahead of it without holding the harness's events, which are kept for it, so the run in flight and the turns queued ahead are never
     * stuck behind it. The turn is the harness's: it ends at its terminal, as Lost when [Runs.harnessIdle] passes without an event, or when it is
     * stopped. Policy is the Session's own; nothing of a prompt's kind carries over. Called under [routing].
     */
    private suspend fun adopting(local: RunId?) {
        val agent = harnessAgent ?: return
        val reply = CompletableDeferred<Slot>()
        post(Command.Reserve(agent, Runs.WhenBusy.WaitThenStart, null, reply))
        val held = Awaiting(local)
        if (local != null) awaitingLock.withLock { awaiting += held }
        if (reply.isCompleted) { adopt(agent, held, reply); return }
        runs.scope.launch {
            try { reply.await() }
            catch (e: CancellationException) { post(Command.Withdraw(reply)); withContext(NonCancellable) { routing.withLock { drop(held) } }; throw e }
            catch (e: Exception) { routing.withLock { drop(held) }; logger.warn { "A turn the harness started in Session $sessionId was not adopted: ${e.message}" }; return@launch }
            routing.withLock { adopt(agent, held, reply) }
        }
    }

    private fun drop(held: Awaiting) {
        awaitingLock.withLock { awaiting -= held }
        held.adopted.complete(Unit)
    }

    private suspend fun adopt(agent: Agent, held: Awaiting, reply: CompletableDeferred<Slot>) {
        val reservation = try { reply.await() }
        catch (e: Exception) { drop(held); logger.warn { "A turn the harness started in Session $sessionId was not adopted: ${e.message}" }; return }
        val local = held.local
        val counted = Job().also { runs.activityState.update { a -> a.copy(runs = a.runs + 1) } }
        counted.invokeOnCompletion { runs.activityState.update { a -> a.copy(runs = a.runs - 1) } }
        try {
            val runId = RunId(runs.ids.next())
            val turn = RunnerTurn(runId, runs.remote(agent, sessionId), { runs.isDeleted(sessionId) }) { entries -> runs.log.appendAll(agent.id, sessionId, entries) }.also { t -> local?.let(t::alias) }
            val sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {
                    if (event is AgentEvent.RunFinished && event.runId == runId || event is AgentEvent.RunError && event.runId == runId) return
                    turn.interaction(event)
                    runs.log.publish(agent.id, sessionId, event); runs.activityState.update { a -> a.copy(steps = a.steps + 1) }
                }
                override suspend fun commit(entries: List<SessionEntry>) { runs.log.appendAll(agent.id, sessionId, entries) }
            }
            ports = TurnPorts(turn, sink)
            val open = runs.log.pending(sessionId).mapTo(mutableSetOf()) { it.id }
            turn.seed(endedLock.withLock { unadopted.filterTo(mutableSetOf()) { it in open }.also { unadopted.clear() } })
            runs.observers.started(agent.id, sessionId, Runs.Kind.Harness)
            withContext(NonCancellable) {
                runs.log.appendCommitted(agent.id, sessionId, listOf(SessionEntry.RunStarted(runId.value, Runs.Kind.Harness.name.lowercase(), harness.id))) { it() }
                runs.log.publish(agent.id, sessionId, AgentEvent.RunStarted(runId))
            }
            val job = runs.scope.launch(start = CoroutineStart.ATOMIC) {
                var stopped = false
                var lost = false
                try {
                    lost = !turn.awaitTerminal(runs.harnessIdle)
                } catch (e: CancellationException) {
                    stopped = true
                    throw e
                } catch (e: Exception) {
                    logger.warn { "run.failed session=${sessionId.value} run=${runId.value} error=${e::class.simpleName}: ${e.message?.take(200)}" }
                } finally {
                    post(Command.Ending(reservation))
                    withContext(NonCancellable + EndingRun(sessionId)) {
                        if (stopped || lost) runCatching { shared?.cancel() }
                        var outcome: RunEndOutcome = RunEndOutcome.Cancelled
                        runCatching {
                            val sealed = turn.seal(if (stopped) RunEndOutcome.Cancelled else RunEndOutcome.Failed("Run failed"))
                            outcome = if (stopped) RunEndOutcome.Cancelled else sealed.outcome
                            if (turn.needsEnd) runs.log.appendAll(agent.id, sessionId, listOf(SessionEntry.RunEnded(runId.value, outcome, sealed.usage)))
                            ended(runId)
                        }.also { ports = null }.onFailure { logger.warn { "run.end.unsaved session=${sessionId.value} run=${runId.value}: ${it.message}" } }
                        try {
                            if (stopped) runs.observers.cancelled(sessionId)
                            runs.observers.ended(agent.id, sessionId, stopped, (outcome as? RunEndOutcome.Failed)?.message)
                        } finally { runs.log.publish(agent.id, sessionId, terminal(runId, outcome)) }
                    }
                }
            }
            bind(reservation, job)
            job.invokeOnCompletion { post(Command.Release(reservation)); counted.complete() }
            while (true) turn.events.emit(held.events.removeFirstOrNull() ?: break)
            drop(held)
        } catch (e: Throwable) {
            ports = null
            drop(held)
            post(Command.Release(reservation))
            counted.complete()
            if (e is CancellationException) throw e
            logger.warn { "A turn the harness started in Session $sessionId was not adopted: ${e.message}" }
        }
    }

    private suspend fun bind(reservation: Slot, job: Job): Boolean {
        val reply = CompletableDeferred<Boolean>()
        post(Command.Bind(reservation, job, reply))
        return reply.await()
    }

    /** The client terminal for a run that ended [outcome]. */
    private fun terminal(runId: RunId, outcome: RunEndOutcome): AgentEvent = when (outcome) {
        is RunEndOutcome.Failed -> AgentEvent.RunError(runId, outcome.message)
        RunEndOutcome.Cancelled -> AgentEvent.RunFinished(runId, cancelled = true)
        else -> AgentEvent.RunFinished(runId)
    }

    /** Sessions whose next queued message waits for its model or attachments to be ready; see [Runs.unblock]. */
    @Volatile var blocked = false

    @Volatile private var pumping: Backoff? = null
    private val pumpLock = Lock()

    /**
     * Delivers what waits in this Session once its run and open interactions are done. It takes no lane, so a report from a child's cleanup never waits
     * on its parent's: whoever queued something calls this after, and a pump that is ending decides to stop or go on under [pumpLock].
     */
    fun pump(delivery: Delivery) {
        val first = pumpLock.withLock {
            pumping?.let { it.kick(); return }
            Backoff(delivery.retry).also { pumping = it }
        }
        runs.scope.launch {
            var backoff = first
            try {
                while (true) {
                    deliver(delivery, backoff)
                    val again = pumpLock.withLock { (!delivery.closing && delivery.pending(sessionId)).also { if (!it) pumping = null } }
                    if (!again) break
                    backoff = Backoff(delivery.retry).also { pumping = it }
                }
            } finally {
                withContext(NonCancellable) {
                    pumpLock.withLock { if (pumping === backoff) pumping = null }
                    if (evicting) runs.evict(sessionId, this@SessionRunner)
                }
            }
        }
    }

    private suspend fun deliver(delivery: Delivery, backoff: Backoff) {
        while (true) {
            join()
            delivery.ready(sessionId)
            backoff.await()
            val started = try { exclusive { !delivery.closing && delivery.step(sessionId) } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // E.g. its journal couldn't be written: the message stays queued, so try again a little later.
                if (delivery.closed(sessionId)) return
                if (backoff.failed(veto = e is VetoedRun)) {
                    logger.error(e) { "Queued delivery in Session $sessionId keeps failing; retrying every ${delivery.retry.slow}ms" }
                    delivery.stalled(sessionId, e)
                }
                logger.warn { "Queued delivery failed in Session $sessionId; retrying in ${backoff.delay}ms: ${e.message}" }
                continue
            }
            if (backoff.reset()) logger.info { "Queued delivery in Session $sessionId recovered" }
            if (!started) return
        }
    }
}

private val ENDING_WAIT = 30.seconds
private const val ENDED_RUNS = 32
