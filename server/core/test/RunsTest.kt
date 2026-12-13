package kinuvo.server

import kinuvo.testing.fixedSources
import kinuvo.testing.testClock

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.*
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.*
import kinuvo.protocol.routine.Routine
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.execution.admitted
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.*

val RunsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("joins waiting on factory open resume once the run ends or its setup fails", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            for (failOpen in listOf(false, true)) {
                val opening = CompletableDeferred<Unit>()
                val prompt = CompletableDeferred<Unit>()
                val factory = object : ExecutionFactory {
                    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                        opening.await()
                        check(!failOpen) { "Factory open failed" }
                        return object : ExecutionSession {
                            override val capabilities = ExecutionCapabilities()
                            override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { prompt.await(); return ExecutionAcceptance() }
                            override suspend fun cancel() {}
                            override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                        }
                    }
                }
                val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
                val start = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { runs.start(fixture.agent, session.id, ExecutionInput("start")) }
                }
                val join = async(start = CoroutineStart.UNDISPATCHED) { runs.join(session.id) }
                assertFalse(join.isCompleted)
                opening.complete(Unit)
                val result = start.await()
                assertEquals(failOpen, result.isFailure)
                testScheduler.advanceUntilIdle()
                assertEquals(failOpen, join.isCompleted)
                prompt.complete(Unit)
                withTimeout(1000) { join.await() }
                result.getOrNull()?.job?.join()
                assertFalse(runs.isActive(session.id))
            }
        }
    }

    test("cancellation during setup or before dispatch finishes and closes the run", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            for (duringSetup in listOf(true, false)) {
                val fixture = RuntimeFixture()
                val session = fixture.store.createSession(fixture.agent.id, "")
                var prompts = 0
                var closed = 0
                val finished = mutableListOf<Boolean>()
                val done = mutableListOf<Boolean>()
                val cancelled = mutableListOf<SessionId>()
                val factory = object : ExecutionFactory {
                    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                        override val capabilities = ExecutionCapabilities()
                        override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { prompts++; awaitCancellation() }
                        override suspend fun close() { closed++ }
                        override suspend fun cancel() {}
                        override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                    }
                }
                val observers = RunObservers()
                val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids, observers)
                val order = mutableListOf<String>()
                observers.register(object : RunObserver {
                    override suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) { if (duringSetup) runs.stop(session) }
                    override suspend fun cancelled(session: SessionId) { cancelled += session }
                    override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) { finished += cancelled; order += "first" }
                }, object : RunObserver {
                    override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) { order += "second" }
                })
                val input = ExecutionInput("start")
                if (duringSetup) {
                    assertFailsWith<Runs.StoppedBeforeStart> { runs.start(fixture.agent, session.id, input, onDone = { done += it }) }
                } else {
                    val run = runs.start(fixture.agent, session.id, input, onDone = { done += it })
                    runs.stop(session.id)
                    run.job.join()
                }
                assertEquals(listOf(true), finished)
                assertEquals(listOf("first", "second"), order)
                assertEquals(listOf(true), done)
                assertEquals(listOf(session.id), cancelled)
                assertEquals(1, closed)
                assertEquals(0, prompts)
                assertTrue(runs.sessions().isEmpty())
                assertEquals(0, runs.activity.value.runs)
            }
        }
    }

    test("a run stopped while it is set up keeps its user message", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val composing = CompletableDeferred<Unit>()
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { composing.complete(Unit); awaitCancellation() }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val run = runs.start(fixture.agent, session.id, ExecutionInput("slow", submissionId = "sent"))
            composing.await()
            runs.stop(session.id)
            run.job.join()
            val entries = fixture.store.entries(fixture.agent.id, session.id)
            assertEquals(listOf("RunStarted", "UserMessage", "RunEnded"), entries.filter { it is SessionEntry.RunStarted || it is SessionEntry.UserMessage || it is SessionEntry.RunEnded }.map { it::class.simpleName })
            assertEquals("sent", entries.filterIsInstance<SessionEntry.UserMessage>().single().submissionId)
            assertEquals(RunEndOutcome.Cancelled, entries.filterIsInstance<SessionEntry.RunEnded>().single().outcome)
            assertTrue(admitted(entries, "sent"))
        }
    }

    test("a Stop right after its input was logged still ends the run, which keeps it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val inner = TestHome(fixedSources()).store
            lateinit var runs: Runs
            val store = object : kinuvo.server.store.Store by inner {
                override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>) =
                    inner.appendAll(agentId, sessionId, entries).also { if (entries.any { it is SessionEntry.RunStarted }) runs.stop(sessionId) }
            }
            val agent = RuntimeFixture().agent
            val session = store.createSession(agent.id, "")
            var prompts = 0
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { prompts++; awaitCancellation() }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            runs = Runs(SessionLog(store, clock = testClock), this, factory, fixedSources().ids)
            val done = mutableListOf<Boolean>()
            val run = runs.start(agent, session.id, ExecutionInput("hi", submissionId = "sent"), onDone = { done += it })
            run.job.join()
            val entries = store.entries(agent.id, session.id)
            assertEquals(listOf("RunStarted", "UserMessage", "RunEnded"), entries.filter { it is SessionEntry.RunStarted || it is SessionEntry.UserMessage || it is SessionEntry.RunEnded }.map { it::class.simpleName })
            assertEquals(RunEndOutcome.Cancelled, entries.filterIsInstance<SessionEntry.RunEnded>().single().outcome)
            assertEquals(listOf(true), done)
            assertEquals(0, prompts)
        }
    }

    test("only stopping every run before its prompt is composed lets the caller deliver it again", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            for ((stopAll, composed) in listOf(true to false, false to false, true to true)) {
                val fixture = RuntimeFixture()
                val session = fixture.store.createSession(fixture.agent.id, "")
                val prompted = CompletableDeferred<Unit>()
                val factory = object : ExecutionFactory {
                    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                        override val capabilities = ExecutionCapabilities()
                        override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                            if (composed) input.onComposed?.invoke()
                            prompted.complete(Unit); awaitCancellation()
                        }
                        override suspend fun cancel() {}
                        override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                    }
                }
                val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
                val interrupted = mutableListOf<RunId>()
                val run = runs.start(fixture.agent, session.id, ExecutionInput("hi"), onInterrupted = { interrupted += it })
                prompted.await()
                if (stopAll) runs.stopAll() else runs.stop(session.id)
                run.job.join()
                assertEquals(if (stopAll && !composed) listOf(run.id) else emptyList(), interrupted, "stopAll=$stopAll composed=$composed")
            }
        }
    }

    test("stopping every run while one is being admitted waits for that run's cleanup", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val inner = TestHome(fixedSources()).store
            lateinit var runs: Runs
            var stoppedAll: List<SessionEntry>? = null
            val store = object : kinuvo.server.store.Store by inner {
                override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> {
                    if (entries.any { it is SessionEntry.RunStarted }) {
                        // stopAll runs while the admission write is in flight, before the run is dispatched.
                        launch { runs.stopAll(); stoppedAll = inner.entries(agentId, sessionId) }
                        yield()
                    }
                    return inner.appendAll(agentId, sessionId, entries)
                }
            }
            val agent = RuntimeFixture().agent
            val session = store.createSession(agent.id, "")
            var prompts = 0
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { prompts++; awaitCancellation() }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            runs = Runs(SessionLog(store, clock = testClock), this, factory, fixedSources().ids)
            val interrupted = mutableListOf<RunId>()
            val done = mutableListOf<Boolean>()
            val run = runs.start(agent, session.id, ExecutionInput("hi", submissionId = "sent"), onDone = { done += it }, onInterrupted = { interrupted += it })
            run.job.join()
            testScheduler.advanceUntilIdle()
            val seen = assertNotNull(stoppedAll)
            assertEquals(RunEndOutcome.Cancelled, seen.filterIsInstance<SessionEntry.RunEnded>().single().outcome)
            assertEquals(0, prompts)
            assertEquals(listOf(run.id), interrupted)
            assertEquals(listOf(true), done)
            assertTrue(runs.sessions().isEmpty())
        }
    }

    test("a run dispatched eagerly doesn't prompt once a Stop came during its admission") {
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val inner = TestHome(fixedSources()).store
            lateinit var runs: Runs
            val store = object : kinuvo.server.store.Store by inner {
                override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>) =
                    inner.appendAll(agentId, sessionId, entries).also { if (entries.any { it is SessionEntry.RunStarted }) runs.stop(sessionId) }
            }
            val agent = RuntimeFixture().agent
            val session = store.createSession(agent.id, "")
            var prompts = 0
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { prompts++; awaitCancellation() }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            runs = Runs(SessionLog(store, clock = testClock), scope, factory, fixedSources().ids)
            // Unconfined runs the run's body inside launch, before start hands the handle its job.
            val run = runs.start(agent, session.id, ExecutionInput("hi"))
            run.job.join()
            assertEquals(0, prompts)
            assertEquals(RunEndOutcome.Cancelled, store.entries(agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>().single().outcome)
        } finally { scope.cancel() }
    }

    test("stopping every run cancels one still opening its execution", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val opening = CompletableDeferred<Unit>()
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession { opening.complete(Unit); awaitCancellation() }
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val done = mutableListOf<Boolean>()
            val start = async { runCatching { runs.start(fixture.agent, session.id, ExecutionInput("hi"), onDone = { done += it }) } }
            opening.await()
            runs.stopAll()
            assertIs<Runs.StoppedBeforeStart>(start.await().exceptionOrNull())
            assertEquals(listOf(true), done)
            assertTrue(fixture.store.entries(fixture.agent.id, session.id).none { it is SessionEntry.RunStarted || it is SessionEntry.UserMessage })
            assertTrue(runs.sessions().isEmpty())
        }
    }

    test("stopping every run cancels one whose started observer is still suspended", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            var opens = 0
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession { opens++; awaitCancellation() }
            }
            val observing = CompletableDeferred<Unit>()
            val ended = mutableListOf<Boolean>()
            val observers = RunObservers().apply { register(object : RunObserver {
                override suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) { observing.complete(Unit); awaitCancellation() }
                override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) { ended += cancelled }
            }) }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids, observers)
            val done = mutableListOf<Boolean>()
            val start = async { runCatching { runs.start(fixture.agent, session.id, ExecutionInput("hi"), onDone = { done += it }) } }
            observing.await()
            runs.stopAll()
            assertIs<Runs.StoppedBeforeStart>(start.await().exceptionOrNull())
            assertEquals(0, opens)
            assertEquals(listOf(true), ended)
            assertEquals(listOf(true), done)
            assertTrue(runs.sessions().isEmpty())
        }
    }

    test("a setup that cancels itself, e.g. timing out, fails the start rather than counting as a Stop", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession =
                    withTimeout(1_000) { awaitCancellation() }
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val done = mutableListOf<Boolean>()
            val failure = runCatching { runs.start(fixture.agent, session.id, ExecutionInput("hi"), onDone = { done += it }) }.exceptionOrNull()
            assertIs<kotlinx.coroutines.TimeoutCancellationException>(failure)
            assertTrue(done.isEmpty())
            assertTrue(runs.sessions().isEmpty())
            assertTrue(fixture.store.entries(fixture.agent.id, session.id).none { it is SessionEntry.RunStarted })
        }
    }

    test("a run whose admission can't be logged closes its execution before releasing the Session", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val inner = TestHome(fixedSources()).store
            val store = object : kinuvo.server.store.Store by inner {
                override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> =
                    if (entries.any { it is SessionEntry.RunStarted }) error("Disk full") else inner.appendAll(agentId, sessionId, entries)
            }
            val agent = RuntimeFixture().agent
            val session = store.createSession(agent.id, "")
            var closed = 0
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = awaitCancellation()
                    override suspend fun close() { closed++ }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            val runs = Runs(SessionLog(store, clock = testClock), this, factory, fixedSources().ids)
            assertFailsWith<IllegalStateException> { runs.start(agent, session.id, ExecutionInput("hi")) }
            assertEquals(1, closed)
            assertTrue(runs.sessions().isEmpty())
            runs.join(session.id)
        }
    }

    test("a Routine run started during the last one's cleanup keeps its own routine entry", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val refA = RoutineRef("a", "Routine A")
            val refB = RoutineRef("b", "Routine B")
            fun turn(ref: RoutineRef) = object : RoutineTurn {
                override val routine: Routine get() = error("Not needed by this test")
                override val ref = ref
                override var outcome: SessionEntry.Outcome? = null
                override val skipped = mutableListOf<String>()
                override fun message(prompt: String) = prompt
                override fun decide(reply: String) {}
                override suspend fun notify(outcome: SessionEntry.Outcome) {}
            }
            var runBStarted = false
            lateinit var runs: Runs
            lateinit var runB: Runs.Run
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                        // Run A finishes right away; run B stays open so its entry can be inspected.
                        if (!runBStarted) return ExecutionAcceptance()
                        awaitCancellation()
                    }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            val observers = RunObservers().apply { register(object : RunObserver {
                // Fires once run A has freed its Session slot and logged its own RunEnded, but before its Job completes:
                // exactly the window a next run can now start in.
                override suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {
                    if (!runBStarted) {
                        runBStarted = true
                        runB = runs.start(fixture.agent, session, ExecutionInput("b", kind = RunKind.Routine(turn(refB))))
                    }
                }
            }) }
            runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids, observers)
            val runA = runs.start(fixture.agent, session.id, ExecutionInput("a", kind = RunKind.Routine(turn(refA))))
            runA.job.join()
            testScheduler.advanceUntilIdle()
            assertTrue(runBStarted)
            assertEquals(refB, runs.routine(session.id))
            runs.stop(session.id)
            runB.job.join()
        }
    }

    test("stop all spares sessions named in except", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val kept = fixture.store.createSession(fixture.agent.id, "")
            val stopped = fixture.store.createSession(fixture.agent.id, "")
            val cancelled = mutableListOf<SessionId>()
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = awaitCancellation()
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            val observers = RunObservers().apply { register(object : RunObserver { override suspend fun cancelled(session: SessionId) { cancelled += session } }) }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids, observers)
            val keptRun = runs.start(fixture.agent, kept.id, ExecutionInput("start"))
            val stoppedRun = runs.start(fixture.agent, stopped.id, ExecutionInput("start"))
            runs.stopAll(except = setOf(kept.id))
            stoppedRun.job.join()
            assertEquals(listOf(stopped.id), cancelled)
            assertEquals(setOf(kept.id), runs.sessions())
            assertTrue(keptRun.job.isActive)
            runs.stopAll()
            keptRun.job.join()
        }
    }
}
