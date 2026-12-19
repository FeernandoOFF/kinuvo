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
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.usage.RequestMetrics
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.execution.admitted
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineExceptionHandler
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
    test("binding submit failure seals the log and revokes its ports", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val bindings = mutableListOf<SessionBinding>()
            val failure = CompletableDeferred<Throwable>()
            val runScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[kotlinx.coroutines.Job]) + CoroutineExceptionHandler { _, e -> failure.complete(e) })
            try {
                val runs = Runs(SessionLog(fixture.store, clock = testClock), runScope, bindingFactory(bindings) { _, _ -> error("Submit failed") }, fixedSources().ids)
                val run = runs.start(fixture.agent, session.id, ExecutionInput("hi"))
                run.job.join()
                assertEquals("Submit failed", failure.await().message)
                val entries = fixture.store.entries(fixture.agent.id, session.id)
                assertEquals(1, entries.filterIsInstance<SessionEntry.RunStarted>().size)
                assertEquals(RunEndOutcome.Failed("Submit failed"), entries.filterIsInstance<SessionEntry.RunEnded>().single().outcome)
                bindings.single().events.emit(HarnessEvent.TurnTerminal(run.id, RunEndOutcome.Completed))
                assertFailsWith<IllegalStateException> { bindings.single().store.append(run.id, emptyList()) }
                assertFalse(runs.isActive(session.id))
            } finally { runScope.cancel() }
        }
    }

    test("a run ends once however its harness repeats, delays or reorders terminals, and a stale generation cannot write", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val bindings = mutableListOf<SessionBinding>()
            val runScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[kotlinx.coroutines.Job]))
            try {
                val factory = bindingFactory(bindings) { binding, input ->
                    val id = checkNotNull(input.runId)
                    binding.events.emit(HarnessEvent.TurnTerminal(RunId("unrelated"), RunEndOutcome.Cancelled))
                    binding.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Failed("first")))
                    binding.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed))
                    binding.events.emit(HarnessEvent.TurnStarted(id))
                    binding.events.emit(HarnessEvent.Lost("late"))
                    ExecutionAcceptance()
                }
                val runs = Runs(SessionLog(fixture.store, clock = testClock), runScope, factory, fixedSources().ids)
                val first = runs.start(fixture.agent, session.id, ExecutionInput("one"))
                first.job.join()
                val second = runs.start(fixture.agent, session.id, ExecutionInput("two"))
                second.job.join()
                val ended = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>()
                assertEquals(listOf(first.id.value, second.id.value), ended.map { it.runId })
                assertEquals(listOf<RunEndOutcome>(RunEndOutcome.Completed, RunEndOutcome.Completed), ended.map { it.outcome })
                val (old, current) = bindings
                assertFailsWith<IllegalStateException> { old.store.append(first.id, emptyList()) }
                assertFailsWith<IllegalStateException> { current.store.append(first.id, emptyList()) }
                assertFailsWith<IllegalStateException> { current.store.append(second.id, emptyList()) }
            } finally { runScope.cancel() }
        }
    }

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

    test("a run started once the last one ended waits out its cleanup, which keeps to its own usage", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val closing = CompletableDeferred<Unit>()
            val order = mutableListOf<String>()
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                        val tokens = if (input.text == "a") 1 else 10
                        state.boundSink().commit(listOf(SessionEntry.Measurement(RequestMetrics(input.text, 0, RequestKind.Chat, "test", "tools", "", 0, inputTokens = tokens))))
                        state.boundSink().publish(AgentEvent.RunFinished(requireNotNull(input.runId)))
                        return ExecutionAcceptance()
                    }
                    // Run "a" holds its cleanup here, after clients already saw the Session idle.
                    override suspend fun close() { if (order.isEmpty()) closing.await() }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            val log = SessionLog(fixture.store, clock = testClock)
            val runs = Runs(log, this, factory, fixedSources().ids)
            runs.start(fixture.agent, session.id, ExecutionInput("a"), onDone = { order += "a done" })
            testScheduler.runCurrent()
            assertEquals(SessionStatus.Idle, log.status(session.id))
            val b = async { runs.start(fixture.agent, session.id, ExecutionInput("b"), reserved = { order += "b reserved" }, onDone = { order += "b done" }) }
            try {
                testScheduler.runCurrent()
                assertFalse(b.isCompleted)
            } finally { closing.complete(Unit) }
            b.await().job.join()
            assertEquals(listOf("a done", "b reserved", "b done"), order)
            val ended = fixture.store.entries(fixture.agent.id, session.id).filterIsInstance<SessionEntry.RunEnded>()
            assertEquals(listOf(RunUsage(inputTokens = 1), RunUsage(inputTokens = 10)), ended.map { it.usage })
        }
    }

    test("a run started after the last one ended is refused once its cleanup outlasts the wait", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val fixture = RuntimeFixture()
            val session = fixture.store.createSession(fixture.agent.id, "")
            val closing = CompletableDeferred<Unit>()
            val factory = object : ExecutionFactory {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = object : ExecutionSession {
                    override val capabilities = ExecutionCapabilities()
                    override suspend fun prompt(input: ExecutionInput) = ExecutionAcceptance()
                    override suspend fun close() { closing.await() }
                    override suspend fun cancel() {}
                    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
                }
            }
            val runs = Runs(SessionLog(fixture.store, clock = testClock), this, factory, fixedSources().ids)
            val a = runs.start(fixture.agent, session.id, ExecutionInput("a"))
            testScheduler.runCurrent()
            val b = async { runCatching { runs.start(fixture.agent, session.id, ExecutionInput("b")) } }
            try {
                testScheduler.advanceTimeBy(31_000)
                testScheduler.runCurrent()
                assertEquals("A run is already active in this session", b.await().exceptionOrNull()?.message)
            } finally { closing.complete(Unit) }
            a.job.join()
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

/** An [ExecutionFactory] whose ported sessions run [turn], recording each run's binding in [bindings]. */
private fun bindingFactory(bindings: MutableList<SessionBinding>, turn: suspend (SessionBinding, ExecutionInput) -> ExecutionAcceptance) = object : ExecutionFactory {
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession = error("Legacy open")
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
        bindings += binding
        return object : ExecutionSession {
            override val capabilities = ExecutionCapabilities()
            override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = error("Legacy prompt")
            override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance = turn(binding, input)
            override suspend fun cancel() {}
            override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
        }
    }
}
