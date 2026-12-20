package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionAcceptance
import kinuvo.harness.ExecutionBroker
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionState
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.HarnessEvent
import kinuvo.harness.RemoteCommit
import kinuvo.harness.RemoteCursor
import kinuvo.server.execution.RemotePort
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.server.execution.Admission
import kinuvo.server.execution.HELD_EVENTS
import kinuvo.server.execution.admitted
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.testing.fixedSources
import kinuvo.testing.testClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.minutes
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private fun scripted(onOpen: (SessionBinding) -> Unit = {}, onCancel: () -> Unit = {}, turn: suspend (SessionBinding, ExecutionInput, SteeringSource) -> ExecutionAcceptance) = object : ExecutionFactory {
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession = error("Legacy open")
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
        onOpen(binding)
        return object : ExecutionSession {
            override val capabilities = ExecutionCapabilities()
            override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = error("Legacy prompt")
            override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance = turn(binding, input, steering)
            override suspend fun cancel() { onCancel() }
            override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
        }
    }
}

private class AppendSpy(val store: kinuvo.server.store.Store) : kinuvo.server.store.Store by store {
    val ends = mutableListOf<SessionEntry.RunEnded>()
    override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> {
        ends += entries.filterIsInstance<SessionEntry.RunEnded>()
        return store.appendAll(agentId, sessionId, entries)
    }
}

val SessionRunnerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a run ends in order: RunEnded, observers, the client terminal, then join", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val log = SessionLog(fixture.store, clock = testClock)
            val order = mutableListOf<String>()
            val observers = RunObservers().apply {
                register(object : RunObserver {
                    override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {
                        val entries = fixture.store.entries(agent, session)
                        order += "observer" + if (entries.any { it is SessionEntry.RunEnded }) " after RunEnded" else " before RunEnded"
                        order += if (log.completion(session) == null) "no terminal yet" else "terminal already published"
                    }
                })
            }
            val factory = scripted { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed, RunUsage(2, 3)))
                ExecutionAcceptance()
            }
            val runs = Runs(log, this, factory, fixedSources().ids, observers)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"), onEvent = { if (it is AgentEvent.RunFinished) order += "terminal" }, onDone = { order += "done" }))
            val join = async(start = CoroutineStart.UNDISPATCHED) { runs.join(session.id); order += "join" }
            run.job.join()
            join.await()
            assertEquals(listOf("observer after RunEnded", "no terminal yet", "terminal", "done", "join"), order)
            val ended = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().single()
            assertEquals(RunEndOutcome.Completed, ended.outcome)
            assertEquals(RunUsage(2, 3), ended.usage)
        }
    }

    test("a terminal without a start ends the run once, and a stopped turn's terminal is taken while its submit is still going", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val sent = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            val factory = scripted { binding, input, _ ->
                try { awaitCancellation() } finally {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Cancelled))
                        sent.complete(Unit)
                        finish.await()
                    }
                }
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi")))
            testScheduler.runCurrent()
            runs.stop(session.id)
            withTimeout(1000) { sent.await() }
            assertFalse(run.job.isCompleted)
            finish.complete(Unit)
            run.job.join()
            val ended = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>()
            assertEquals(listOf<RunEndOutcome>(RunEndOutcome.Cancelled), ended.map { it.outcome })
        }
    }

    test("a failed submit is sealed in the log and published as the run's error", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val failure = CompletableDeferred<Throwable>()
            val runScope = CoroutineScope(coroutineContext + kotlinx.coroutines.SupervisorJob(coroutineContext[kotlinx.coroutines.Job]) + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> failure.complete(e) })
            try {
                val events = mutableListOf<AgentEvent>()
                val runs = Runs(SessionLog(fixture.store, clock = testClock), runScope, scripted { _, _, _ -> error("Submit failed") }, fixedSources().ids)
                val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"), onEvent = { events += it }))
                run.job.join()
                failure.await()
                val entries = fixture.store.entries(fixture.agent.id, session.id)
                assertEquals(RunEndOutcome.Failed("Submit failed"), entries.filterIsInstance<SessionEntry.RunEnded>().single().outcome)
                assertEquals(AgentEvent.RunError(run.id, "Submit failed"), events.last())
            } finally { runScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    test("a recorded stop wins over the harness's terminal, which wins over the submit's own outcome", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val running = CompletableDeferred<Unit>()
            val factory = scripted { binding, input, _ ->
                if (input.text == "stopped") {
                    binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Failed("harness failed")))
                    running.complete(Unit)
                    awaitCancellation()
                }
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Failed("harness failed")))
                ExecutionAcceptance()
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("stopped"))).also { running.await(); runs.stop(session.id) }.job.join()
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("failed"))).job.join()
            val outcomes = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().map { it.outcome }
            assertEquals(listOf<RunEndOutcome>(RunEndOutcome.Cancelled, RunEndOutcome.Failed("harness failed")), outcomes)
        }
    }

    test("a safe-point drain neither waits on the delivery lane nor reaches the runner once the run is over", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val drained = mutableListOf<List<SessionEntry>>()
            val sources = mutableListOf<SteeringSource>()
            val factory = scripted { binding, input, steering ->
                sources += steering
                drained += steering.drain()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                drained += steering.drain()
                ExecutionAcceptance()
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val held = CompletableDeferred<Unit>()
            val lane = launch { runs.runner(session.id).exclusive { held.await() } }
            testScheduler.runCurrent()
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"), steering = { listOf(SessionEntry.Notice("n", "test", "steered")) }))
            run.job.join()
            assertEquals(listOf(listOf<SessionEntry>(SessionEntry.Notice("n", "test", "steered")), emptyList()), drained)
            assertTrue(lane.isActive)
            held.complete(Unit)
        }
    }

    test("a mailbox command runs between runs, and a second start in a busy Session is refused", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted { _, _, _ -> ExecutionAcceptance() }, fixedSources().ids)
            val runner = runs.runner(session.id)
            val inside = CompletableDeferred<Boolean>()
            runner.probe { inside.complete(true) }
            assertTrue(inside.await())
            assertNull(runs.routine(session.id))
            assertIs<Runs.Busy>(runCatching {
                val parked = CompletableDeferred<Unit>()
                val busy = Runs(SessionLog(fixture.store, clock = testClock), this, scripted { _, _, _ -> parked.await(); ExecutionAcceptance() }, fixedSources().ids)
                busy.admit(session.id, Admission(fixture.agent, ExecutionInput("one")))
                try { busy.admit(session.id, Admission(fixture.agent, ExecutionInput("two"))) } finally { parked.complete(Unit); busy.join(session.id) }
            }.exceptionOrNull())
        }
    }

    test("a send once a run shows idle waits out its cleanup, also after a setup failure", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            for (setupFailure in listOf(false, true)) {
                val fixture = RuntimeFixture()
                val session = fixture.store.createSession(fixture.agent.id, "")
                val cleaning = CompletableDeferred<Unit>()
                val cleaned = CompletableDeferred<Unit>()
                val idle = CompletableDeferred<Unit>()
                val waiting = CompletableDeferred<Unit>()
                val factory = scripted { binding, input, _ ->
                    if (input.text == "first") {
                        if (setupFailure) { input.onSetupFailure?.invoke(IllegalStateException("Setup failed")); cleaning.await() }
                        else binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                    } else binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                    ExecutionAcceptance()
                }
                val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
                runs.awaitingEnd = { waiting.complete(Unit) }
                val first = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("first", onSetupFailure = { }), onEvent = { if (it is AgentEvent.RunFinished || it is AgentEvent.RunError) idle.complete(Unit) }, onDone = { cleaned.await() }))
                idle.await()
                val second = async { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("second"))) }
                withTimeout(1000) { waiting.await() }
                assertFalse(second.isCompleted)
                cleaning.complete(Unit)
                cleaned.complete(Unit)
                first.job.join()
                withTimeout(1000) { second.await().job.join() }
            }
        }
    }

    test("a run's cleanup waits for another Session's cleanup, and only its own returns at once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val one = fixture.store.createSession(fixture.agent.id, "").id
            val two = fixture.store.createSession(fixture.agent.id, "").id
            val holding = CompletableDeferred<Unit>()
            val hold = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            val factory = scripted { binding, input, _ ->
                if (binding.state.sessionId == one) holding.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val second = runs.admit(two, Admission(fixture.agent, ExecutionInput("two"), onDone = { hold.await(); order += "two done" }))
            val first = runs.admit(one, Admission(fixture.agent, ExecutionInput("one"), onDone = { runs.awaitEnded(one); runs.awaitEnded(two); order += "one saw two end" }))
            testScheduler.runCurrent()
            holding.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(emptyList(), order)
            hold.complete(Unit)
            withTimeout(1000) { first.job.join(); second.job.join() }
            assertEquals(listOf("two done", "one saw two end"), order)
        }
    }

    test("a shut down Runs refuses new runs, and a runner evicted while busy goes when its run releases", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val held = CompletableDeferred<Unit>()
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted { _, _, _ -> held.await(); ExecutionAcceptance() }, fixedSources().ids)
            val runner = runs.runner(session.id)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi")))
            runs.evict(session.id)
            assertSame(runner, runs.runner(session.id))
            held.complete(Unit)
            run.job.join()
            assertNotSame(runner, runs.runner(session.id))
            runs.shutdown()
            assertFailsWith<Runs.ShutDown> { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("again"))) }
        }
    }

    test("a runner evicted while a send waits out the last run's cleanup does not reserve the Session behind the Server's back", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val cleaned = CompletableDeferred<Unit>()
            val idle = CompletableDeferred<Unit>()
            val waiting = CompletableDeferred<Unit>()
            val held = CompletableDeferred<Unit>()
            val factory = scripted { binding, input, _ ->
                if (input.text == "second") held.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            runs.awaitingEnd = { waiting.complete(Unit) }
            val orphan = runs.runner(session.id)
            val first = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("first"), onEvent = { if (it is AgentEvent.RunFinished) idle.complete(Unit) }, onDone = { cleaned.await() }))
            // Runs after the runner's own handler: the Session is idle, and the waiting send has not reserved it yet.
            first.job.invokeOnCompletion { runs.evict(session.id) }
            idle.await()
            val second = async { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("second"))) }
            withTimeout(1000) { waiting.await() }
            cleaned.complete(Unit)
            val run = withTimeout(1000) { second.await() }
            assertNotSame(orphan, runs.runner(session.id))
            assertTrue(runs.isActive(session.id))
            assertIs<Runs.Busy>(runCatching { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("third"))) }.exceptionOrNull())
            held.complete(Unit)
            withTimeout(1000) { run.job.join() }
            assertFalse(runs.isActive(session.id))
        }
    }

    test("the Session's one opened session reports to the run holding it: a finished run's late events reach neither the next run nor the log", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val bindings = mutableListOf<SessionBinding>()
            val factory = scripted(onOpen = { bindings += it }) { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed, RunUsage(1, 1)))
                ExecutionAcceptance()
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val first = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("one")))
            first.job.join()
            val binding = bindings.single()
            binding.events.emit(HarnessEvent.Lost("late"))
            binding.events.emit(HarnessEvent.TurnTerminal(first.id, RunEndOutcome.Cancelled))
            binding.state.boundSink().publish(AgentEvent.TextMessageContent("late", "late"))
            assertFailsWith<IllegalStateException> { binding.store.append(first.id, emptyList()) }
            val events = mutableListOf<AgentEvent>()
            val second = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("two"), onEvent = { events += it }))
            second.job.join()
            assertEquals(1, bindings.size)
            assertTrue(events.none { it is AgentEvent.TextMessageContent })
            assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Completed), fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().map { it.outcome })
            runs.shutdown()
        }
    }

    test("a busy Session fails the run asking to fail, and starts the one asking to wait once the run before it ends", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val held = CompletableDeferred<Unit>()
            val ran = mutableListOf<String>()
            val factory = scripted { binding, input, _ ->
                ran += input.text
                if (input.text == "first") held.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val first = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("first")))
            testScheduler.runCurrent()
            assertIs<Runs.Busy>(runCatching { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("refused"), Runs.WhenBusy.Fail)) }.exceptionOrNull())
            val waiting = async { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("report"), Runs.WhenBusy.WaitThenStart, Runs.Kind.Report)) }
            testScheduler.runCurrent()
            assertFalse(waiting.isCompleted)
            held.complete(Unit)
            first.job.join()
            withTimeout(1000) { waiting.await() }.job.join()
            assertEquals(listOf("first", "report"), ran)
            runs.shutdown()
        }
    }

    test("a Stop at any point of admission ends the run once and frees the Session, 50 times", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            repeat(50) { round ->
                val fixture = RuntimeFixture()
                val session = fixture.store.createSession(fixture.agent.id, "")
                val opening = CompletableDeferred<Unit>()
                val observers = RunObservers().apply {
                    register(object : RunObserver { override suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) { repeat(round % 3) { yield() } } })
                }
                val factory = scripted(onOpen = { opening.complete(Unit) }) { binding, input, _ ->
                    try { awaitCancellation() } finally { withContext(NonCancellable) { binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Cancelled)) } }
                }
                val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids, observers)
                val started = async(start = CoroutineStart.UNDISPATCHED) { runCatching { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"))) } }
                repeat(round % 7) { yield() }
                runs.stop(session.id)
                val result = withTimeout(1000) { started.await() }
                result.getOrNull()?.job?.let { withTimeout(1000) { it.join() } }
                result.exceptionOrNull()?.let { assertIs<Runs.StoppedBeforeStart>(it) }
                withTimeout(1000) { runs.join(session.id) }
                assertTrue(runs.sessions().isEmpty())
                val ended = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>()
                assertTrue(ended.size <= 1 && ended.all { it.outcome == RunEndOutcome.Cancelled })
                val again = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("again")))
                runs.stop(session.id)
                withTimeout(1000) { again.job.join() }
            }
        }
    }

    test("a parent and child stopping, finishing and relaying through each other never wait on each other, 50 times", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            repeat(50) { round ->
                val fixture = RuntimeFixture()
                val parent = fixture.store.createSession(fixture.agent.id, "").id
                val child = fixture.store.createSession(fixture.agent.id, "").id
                val gates = mapOf(parent to CompletableDeferred<Unit>(), child to CompletableDeferred<Unit>())
                lateinit var runs: Runs
                val observers = RunObservers().apply {
                    register(object : RunObserver {
                        override suspend fun cancelled(session: SessionId) { if (session == parent) runs.stop(child) }
                        override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {
                            repeat(round % 3) { yield() }
                            if (session == child) runs.stop(parent)
                        }
                    })
                }
                val factory = scripted { binding, input, _ ->
                    gates.getValue(binding.state.sessionId).await()
                    binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                    ExecutionAcceptance()
                }
                runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids, observers)
                val parentRun = runs.admit(parent, Admission(fixture.agent, ExecutionInput("parent")))
                val childRun = runs.admit(child, Admission(fixture.agent, ExecutionInput("child")))
                repeat(round % 4) { yield() }
                when (round % 3) {
                    0 -> { runs.stop(parent); gates.getValue(child).complete(Unit) }
                    1 -> { gates.getValue(child).complete(Unit); runs.stop(parent) }
                    else -> { runs.stop(child); runs.stop(parent) }
                }
                withTimeout(1000) { parentRun.job.join(); childRun.job.join(); runs.join(parent); runs.join(child) }
                assertTrue(runs.sessions().isEmpty())
                for (id in listOf(parent, child)) assertEquals(1, fixture.store.entries(fixture.agent.id, id).count { it is SessionEntry.RunEnded })
            }
        }
    }

    test("a Stop after a caller took its input and before its run was reserved refuses the admission", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            val taken = runs.runner(session.id).stops
            runs.stop(session.id)
            assertFailsWith<Runs.StopRaced> { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"), stops = taken)) }
            assertFalse(runs.isActive(session.id))
            assertEquals(emptyList(), fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunStarted>())
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"), stops = runs.runner(session.id).stops)).job.join()
            assertEquals(1, fixture.store.entries(fixture.agent.id, session.id).count { it is SessionEntry.RunEnded })
        }
    }

    test("a RunEnded the harness committed through the run's store is its terminal append, so the run ends once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val ended = mutableListOf<RunEndOutcome?>()
            val observers = RunObservers().apply { register(object : RunObserver { override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) { ended += RunEndOutcome.Completed } }) }
            val spy = AppendSpy(fixture.store)
            val runs = Runs(SessionLog(spy, clock = testClock), this, scripted { binding, input, _ ->
                val id = checkNotNull(input.runId)
                binding.store.append(id, listOf(SessionEntry.AssistantMessage("done", "m"), SessionEntry.RunEnded(id.value, RunEndOutcome.Failed("durable"))))
                binding.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids, observers)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"))).job.join()
            val endings = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>()
            assertEquals(listOf<RunEndOutcome>(RunEndOutcome.Failed("durable")), endings.map { it.outcome })
            assertEquals(1, spy.ends.size)
            assertEquals(1, ended.size)
        }
    }

    test("a Remote checkpoint with the run's RunEnded reaches the host's port and is the run's only end", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val spy = AppendSpy(fixture.store)
            val log = SessionLog(spy, clock = testClock)
            val cursors = mutableListOf<RemoteCursor>()
            val port = RemotePort({ cursors.lastOrNull() }) { commits, cursor -> log.appendAll(fixture.agent.id, session.id, commits.flatMap { it.entries }); cursors += cursor }
            val runs = Runs(log, this, scripted { binding, input, _ ->
                val id = checkNotNull(input.runId)
                assertEquals(null, binding.store.remoteCursor())
                binding.store.commitRemote(listOf(RemoteCommit(id, listOf(SessionEntry.AssistantMessage("done", "m"), SessionEntry.RunEnded(id.value, RunEndOutcome.Completed)))), RemoteCursor(session.id))
                assertEquals(session.id, binding.store.remoteCursor()?.sessionId)
                binding.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids, remote = { _, _ -> port })
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"))).job.join()
            assertEquals(1, spy.ends.size)
            assertEquals(1, cursors.size)
        }
    }

    test("a Remote checkpoint that arrives after its run ended carries no second RunEnded, whichever run is active", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val spy = AppendSpy(fixture.store)
            val log = SessionLog(spy, clock = testClock)
            val checkpoints = mutableListOf<List<SessionEntry>>()
            val port = RemotePort({ null }) { commits, _ -> checkpoints += commits.flatMap { it.entries } }
            lateinit var bound: SessionBinding
            val turns = ArrayDeque<CompletableDeferred<RunId>>().apply { addLast(CompletableDeferred()); addLast(CompletableDeferred()) }
            val runs = Runs(log, this, scripted({ bound = it }) { _, input, _ ->
                turns.removeFirst().complete(checkNotNull(input.runId))
                awaitCancellation()
            }, fixedSources().ids, remote = { _, _ -> port })
            val first = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("a")))
            runs.stop(session.id)
            first.job.join()
            val aId = first.id
            val late = SessionEntry.RunEnded(aId.value, RunEndOutcome.Completed)
            bound.store.commitRemote(listOf(RemoteCommit(aId, listOf(late, SessionEntry.Notice("n", "test", "kept")))), RemoteCursor(session.id))
            assertEquals(1, spy.ends.size)
            assertEquals(listOf("kept"), checkpoints.single().filterIsInstance<SessionEntry.Notice>().map { it.message })
            assertTrue(checkpoints.single().none { it is SessionEntry.RunEnded })
            val second = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("b")))
            bound.store.commitRemote(listOf(RemoteCommit(aId, listOf(late))), RemoteCursor(session.id))
            assertTrue(checkpoints.last().none { it is SessionEntry.RunEnded })
            runs.stop(session.id)
            second.job.join()
        }
    }

    test("an approval raised before the harness's turn is adopted holds its idle clock", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"))).job.join()
            val link = PendingInteraction.OpenLink(InteractionId("i"), "m", "https://example.com", "example.com")
            bound.state.boundSink().publish(AgentEvent.InteractionRequested(link))
            bound.events.emit(HarnessEvent.TurnStarted(null, RunId("local-1")))
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(30.minutes)
            assertTrue(runs.isActive(session.id))
            bound.state.boundSink().publish(AgentEvent.InteractionResolved(link.id))
            bound.events.emit(HarnessEvent.TurnTerminal(RunId("local-1"), RunEndOutcome.Completed))
            runs.join(session.id)
            val started = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunStarted>().last()
            assertEquals(kinuvo.harness.BUILT_IN_HARNESS.id, started.connectionId)
        }
    }

    test("a harness that goes quiet is cancelled when its turn ends as Lost", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            var cancelled = 0
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }, { cancelled++ }) { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"))).job.join()
            bound.events.emit(HarnessEvent.TurnStarted(null, RunId("local-1")))
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(11.minutes)
            runs.join(session.id)
            assertEquals(1, cancelled)
        }
    }

    test("a harness turn waiting on an approval is not lost while it is open", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"))).job.join()
            bound.events.emit(HarnessEvent.TurnStarted(null, RunId("local-1")))
            testScheduler.runCurrent()
            val link = PendingInteraction.OpenLink(InteractionId("i"), "m", "https://example.com", "example.com")
            bound.state.boundSink().publish(AgentEvent.InteractionRequested(link))
            testScheduler.advanceTimeBy(30.minutes)
            assertTrue(runs.isActive(session.id))
            bound.state.boundSink().publish(AgentEvent.InteractionResolved(link.id))
            bound.events.emit(HarnessEvent.TurnTerminal(RunId("local-1"), RunEndOutcome.Completed))
            runs.join(session.id)
            assertEquals(RunEndOutcome.Completed, fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().last().outcome)
        }
    }

    test("a Stop's partial output and Notice reach the log even when the harness reports them after the run ended", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val started = CompletableDeferred<RunId>()
            lateinit var bound: SessionBinding
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { _, input, _ ->
                started.complete(checkNotNull(input.runId))
                awaitCancellation()
            }, fixedSources().ids)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi")))
            val id = started.await()
            runs.stop(session.id)
            run.job.join()
            val partial = listOf(SessionEntry.AssistantMessage("partial", "m"), SessionEntry.Notice("n", "interrupted", "The harness stopped this turn (cancelled)."))
            bound.events.emit(HarnessEvent.Commit(id, partial, written = false))
            val entries = fixture.store.entries(fixture.agent.id, session.id)
            assertTrue(entries.any { it is SessionEntry.AssistantMessage && it.text == "partial" })
            assertTrue(entries.any { it is SessionEntry.Notice && it.code == "interrupted" })
        }
    }

    test("a turn the harness starts by itself runs as a harness run, whose local ids map to it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val kinds = mutableListOf<Runs.Kind>()
            val observers = RunObservers().apply { register(object : RunObserver { override suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) { kinds += kind } }) }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids, observers)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"))).job.join()
            val local = RunId("local-1")
            bound.events.emit(HarnessEvent.TurnStarted(null, local))
            assertTrue(runs.isActive(session.id))
            bound.store.append(local, listOf(SessionEntry.AssistantMessage("by itself", "m")))
            bound.events.emit(HarnessEvent.TurnTerminal(local, RunEndOutcome.Completed))
            runs.join(session.id)
            val entries = fixture.store.entries(fixture.agent.id, session.id)
            val started = entries.filterIsInstance<SessionEntry.RunStarted>().last()
            assertEquals("harness", started.kind)
            assertEquals(listOf(Runs.Kind.User, Runs.Kind.Harness), kinds)
            assertEquals(started.runId, entries.filterIsInstance<SessionEntry.RunEnded>().last().runId)
            assertEquals(RunEndOutcome.Completed, entries.filterIsInstance<SessionEntry.RunEnded>().last().outcome)
            assertTrue(entries.indexOfFirst { it is SessionEntry.AssistantMessage && it.text == "by itself" } > entries.indexOf(started))
            assertFalse(runs.isActive(session.id))
        }
    }

    test("a harness turn that reports nothing for the idle time ends as Lost and frees the Session", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi"))).job.join()
            bound.events.emit(HarnessEvent.TurnStarted(null, RunId("local-1")))
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(9.minutes)
            bound.events.emit(HarnessEvent.Output(RunId("local-1"), AgentEvent.TextMessageContent("m", "still here")))
            testScheduler.advanceTimeBy(9.minutes)
            assertTrue(runs.isActive(session.id))
            testScheduler.advanceTimeBy(2.minutes)
            runs.join(session.id)
            assertEquals(RunEndOutcome.Failed("Harness connection lost"), fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().last().outcome)
            assertFalse(runs.isActive(session.id))
        }
    }

    test("a turn the harness adopts after refusing the dispatched one runs once that run is over", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val adopted = CompletableDeferred<Unit>()
            val runScope = CoroutineScope(coroutineContext + kotlinx.coroutines.SupervisorJob(coroutineContext[kotlinx.coroutines.Job]) + kotlinx.coroutines.CoroutineExceptionHandler { _, _ -> })
            val runs = Runs(SessionLog(fixture.store, clock = testClock), runScope, scripted({ bound = it }) { binding, _, _ ->
                runScope.launch { binding.events.emit(HarnessEvent.TurnStarted(null, RunId("local-1"))); adopted.complete(Unit) }
                testScheduler.runCurrent()
                throw ExecutionRejected("The harness is already running a turn")
            }, fixedSources().ids)
            try {
                val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi")))
                run.job.join()
                withTimeout(1000) { adopted.await() }
                assertTrue(runs.isActive(session.id))
                bound.events.emit(HarnessEvent.TurnTerminal(RunId("local-1"), RunEndOutcome.Completed))
                runs.join(session.id)
                val entries = fixture.store.entries(fixture.agent.id, session.id)
                assertEquals(listOf("user", "harness"), entries.filterIsInstance<SessionEntry.RunStarted>().map { it.kind })
                assertEquals(listOf<RunEndOutcome>(RunEndOutcome.Failed("The harness is already running a turn"), RunEndOutcome.Completed), entries.filterIsInstance<SessionEntry.RunEnded>().map { it.outcome })
            } finally { runScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        }
    }

    test("an approval resolved while another run held the Session does not hold a later harness turn's idle clock", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                if (++calls == 2) gate.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            runs.admit(session.id, Admission(fixture.agent, ExecutionInput("a"))).job.join()
            val link = PendingInteraction.OpenLink(InteractionId("i"), "m", "https://example.com", "example.com")
            bound.state.boundSink().publish(AgentEvent.InteractionRequested(link))
            val second = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("b")))
            testScheduler.runCurrent()
            bound.state.boundSink().publish(AgentEvent.InteractionResolved(link.id))
            gate.complete(Unit)
            second.job.join()
            bound.events.emit(HarnessEvent.TurnStarted(null, RunId("local-1")))
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(11.minutes)
            runs.join(session.id)
            assertEquals(RunEndOutcome.Failed("Harness connection lost"), fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().last().outcome)
        }
    }

    test("a turn the harness starts while a run is queued does not stall the Session's events", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val first = CompletableDeferred<Unit>()
            var calls = 0
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                if (++calls == 1) first.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            val a = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("a")))
            testScheduler.runCurrent()
            val queued = async { runs.admit(session.id, Admission(fixture.agent, ExecutionInput("b"), busy = Runs.WhenBusy.WaitThenStart)) }
            testScheduler.runCurrent()
            val local = RunId("local-1")
            val harness = launch {
                bound.events.emit(HarnessEvent.TurnStarted(null, local))
                bound.events.emit(HarnessEvent.Commit(local, listOf(SessionEntry.AssistantMessage("by itself", "m")), written = false))
                bound.events.emit(HarnessEvent.TurnTerminal(local, RunEndOutcome.Completed))
            }
            testScheduler.runCurrent()
            assertTrue(harness.isCompleted)
            first.complete(Unit)
            a.job.join()
            queued.await().job.join()
            while (runs.isActive(session.id)) runs.join(session.id)
            val entries = fixture.store.entries(fixture.agent.id, session.id)
            assertEquals(listOf("user", "user", "harness"), entries.filterIsInstance<SessionEntry.RunStarted>().map { it.kind })
            assertEquals(listOf<RunEndOutcome>(RunEndOutcome.Completed, RunEndOutcome.Completed, RunEndOutcome.Completed), entries.filterIsInstance<SessionEntry.RunEnded>().map { it.outcome })
            val harnessStart = entries.indexOfLast { it is SessionEntry.RunStarted }
            assertTrue(entries.indexOfFirst { it is SessionEntry.AssistantMessage && it.text == "by itself" } > harnessStart)
        }
    }

    test("a Remote checkpoint for a deleted Session is not committed", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val committed = mutableListOf<RemoteCommit>()
            val port = RemotePort({ null }) { commits, _ -> committed += commits }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids, remote = { _, _ -> port })
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi")))
            run.job.join()
            val notice = RemoteCommit(run.id, listOf(SessionEntry.Notice("n", "test", "x")))
            bound.store.commitRemote(listOf(notice), RemoteCursor(session.id))
            assertEquals(1, committed.size)
            runs.delete(session.id)
            bound.store.commitRemote(listOf(notice), RemoteCursor(session.id))
            assertEquals(1, committed.size)
        }
    }

    test("entries written after a run's RunEnded leave the log's projections intact", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val log = SessionLog(fixture.store, clock = testClock)
            val started = CompletableDeferred<RunId>()
            lateinit var bound: SessionBinding
            var calls = 0
            val runs = Runs(log, this, scripted({ bound = it }) { binding, input, _ ->
                if (++calls == 1) { started.complete(checkNotNull(input.runId)); awaitCancellation() }
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi", submissionId = "first")))
            val id = started.await()
            runs.stop(session.id)
            run.job.join()
            bound.events.emit(HarnessEvent.Commit(id, listOf(SessionEntry.AssistantMessage("partial", "m"), SessionEntry.Notice("n", "interrupted", "stopped")), written = false))
            val entries = fixture.store.entries(fixture.agent.id, session.id)
            val ended = entries.indexOfFirst { it is SessionEntry.RunEnded }
            assertTrue(entries.indexOfFirst { it is SessionEntry.AssistantMessage && it.text == "partial" } > ended)
            assertTrue(log.interruptedRuns(fixture.agent.id, session.id, entries).isEmpty())
            val next = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("again", submissionId = "second")))
            next.job.join()
            val all = fixture.store.entries(fixture.agent.id, session.id)
            assertEquals(2, all.filterIsInstance<SessionEntry.RunEnded>().size)
            assertTrue(admitted(all, "first"))
            assertTrue(log.interruptedRuns(fixture.agent.id, session.id, all).isEmpty())
        }
    }

    test("a seal that timed out with the end uncertain leaves a retried checkpoint's RunEnded in place", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val spy = AppendSpy(fixture.store)
            val log = SessionLog(spy, clock = testClock)
            val gate = CompletableDeferred<Unit>()
            val checkpoints = mutableListOf<List<SessionEntry>>()
            var first = true
            val port = RemotePort({ null }) { commits, _ -> if (first) { first = false; gate.await() }; checkpoints += commits.flatMap { it.entries } }
            lateinit var bound: SessionBinding
            val runs = Runs(log, this, scripted({ bound = it }) { binding, input, _ ->
                val id = checkNotNull(input.runId)
                launch { binding.store.commitRemote(listOf(RemoteCommit(id, listOf(SessionEntry.RunEnded(id.value, RunEndOutcome.Completed)))), RemoteCursor(session.id)) }
                testScheduler.runCurrent()
                binding.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids, remote = { _, _ -> port })
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("hi")))
            run.job.join()
            assertTrue(spy.ends.isEmpty())
            gate.complete(Unit)
            testScheduler.runCurrent()
            bound.store.commitRemote(listOf(RemoteCommit(run.id, listOf(SessionEntry.RunEnded(run.id.value, RunEndOutcome.Completed)))), RemoteCursor(session.id))
            assertEquals(2, checkpoints.count { c -> c.any { it is SessionEntry.RunEnded } })
        }
    }

    test("a harness turn waiting behind a run is not adopted once its Session is deleted", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val starts = mutableListOf<SessionEntry.RunStarted>()
            val store = object : kinuvo.server.store.Store by fixture.store {
                override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> {
                    starts += entries.filterIsInstance<SessionEntry.RunStarted>()
                    return fixture.store.appendAll(agentId, sessionId, entries)
                }
            }
            lateinit var bound: SessionBinding
            val gate = CompletableDeferred<Unit>()
            val runs = Runs(SessionLog(store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                gate.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("a")))
            testScheduler.runCurrent()
            bound.events.emit(HarnessEvent.TurnStarted(null, RunId("local-1")))
            testScheduler.runCurrent()
            runs.delete(session.id)
            gate.complete(Unit)
            run.job.join()
            testScheduler.runCurrent()
            assertEquals(listOf("user"), starts.map { it.kind })
            assertFalse(runs.isActive(session.id))
        }
    }

    test("an approval a held harness turn raises while another run holds the Session holds its idle clock once adopted", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val gate = CompletableDeferred<Unit>()
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                gate.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("a")))
            testScheduler.runCurrent()
            val local = RunId("local-1")
            bound.events.emit(HarnessEvent.TurnStarted(null, local))
            val link = PendingInteraction.OpenLink(InteractionId("i"), "m", "https://example.com", "example.com")
            bound.state.boundSink().publish(AgentEvent.InteractionRequested(link))
            gate.complete(Unit)
            run.job.join()
            testScheduler.runCurrent()
            testScheduler.advanceTimeBy(30.minutes)
            assertTrue(runs.isActive(session.id))
            bound.state.boundSink().publish(AgentEvent.InteractionResolved(link.id))
            bound.events.emit(HarnessEvent.TurnTerminal(local, RunEndOutcome.Completed))
            runs.join(session.id)
            assertEquals(RunEndOutcome.Completed, fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().last().outcome)
        }
    }

    test("a write a harness made for a held turn lands before the turn's buffered terminal", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val gate = CompletableDeferred<Unit>()
            var calls = 0
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                if (++calls == 1) gate.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("a")))
            testScheduler.runCurrent()
            val local = RunId("local-1")
            bound.events.emit(HarnessEvent.TurnStarted(null, local))
            val write = async { runCatching { bound.store.append(local, listOf(SessionEntry.AssistantMessage("held write", "m"))) } }
            testScheduler.runCurrent()
            bound.events.emit(HarnessEvent.TurnTerminal(local, RunEndOutcome.Completed))
            gate.complete(Unit)
            run.job.join()
            while (runs.isActive(session.id)) runs.join(session.id)
            assertTrue(write.await().isSuccess)
            val entries = fixture.store.entries(fixture.agent.id, session.id)
            val written = entries.indexOfFirst { it is SessionEntry.AssistantMessage && it.text == "held write" }
            assertTrue(written > entries.indexOfLast { it is SessionEntry.RunStarted })
            assertTrue(written < entries.indexOfLast { it is SessionEntry.RunEnded })
            assertEquals(listOf<RunEndOutcome>(RunEndOutcome.Completed, RunEndOutcome.Completed), entries.filterIsInstance<SessionEntry.RunEnded>().map { it.outcome })
        }
    }

    test("a Remote checkpoint for a held harness turn waits until the turn is adopted", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val committed = mutableListOf<RemoteCommit>()
            val port = RemotePort({ null }) { commits, _ -> committed += commits }
            val gate = CompletableDeferred<Unit>()
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                gate.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids, remote = { _, _ -> port })
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("a")))
            testScheduler.runCurrent()
            val local = RunId("local-1")
            bound.events.emit(HarnessEvent.TurnStarted(null, local))
            val checkpoint = async { bound.store.commitRemote(listOf(RemoteCommit(local, listOf(SessionEntry.Notice("n", "test", "held")))), RemoteCursor(session.id)) }
            testScheduler.runCurrent()
            assertFalse(checkpoint.isCompleted)
            assertTrue(committed.isEmpty())
            gate.complete(Unit)
            run.job.join()
            testScheduler.runCurrent()
            checkpoint.await()
            assertEquals(1, committed.size)
            bound.events.emit(HarnessEvent.TurnTerminal(local, RunEndOutcome.Completed))
            runs.join(session.id)
        }
    }

    test("a held harness turn that outgrows its buffer ends as lost", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            lateinit var bound: SessionBinding
            val gate = CompletableDeferred<Unit>()
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, scripted({ bound = it }) { binding, input, _ ->
                gate.await()
                binding.events.emit(HarnessEvent.TurnTerminal(checkNotNull(input.runId), RunEndOutcome.Completed))
                ExecutionAcceptance()
            }, fixedSources().ids)
            val run = runs.admit(session.id, Admission(fixture.agent, ExecutionInput("a")))
            testScheduler.runCurrent()
            val local = RunId("local-1")
            bound.events.emit(HarnessEvent.TurnStarted(null, local))
            repeat(HELD_EVENTS + 1) { bound.events.emit(HarnessEvent.Commit(local, listOf(SessionEntry.AssistantMessage("part $it", "m$it")), written = true)) }
            gate.complete(Unit)
            run.job.join()
            while (runs.isActive(session.id)) runs.join(session.id)
            val ended = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().last()
            assertIs<RunEndOutcome.Failed>(ended.outcome)
        }
    }
}
