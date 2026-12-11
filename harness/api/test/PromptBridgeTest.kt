package kinuvo.harness

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.*

private val quietSink = object : ExecutionSink {
    override suspend fun publish(event: AgentEvent) {}
    override suspend fun commit(entries: List<SessionEntry>) {}
}

private val registration = AgentRegistration(AgentId("a"), "A", "kinuvo")

private class OldSession(val state: ExecutionState) : ExecutionSession {
    val prompts = mutableListOf<ExecutionInput>()
    val steered = mutableListOf<List<SessionEntry>>()
    var during: suspend () -> Unit = {}
    override val capabilities = ExecutionCapabilities()
    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
        prompts += input
        steered += input.steering()
        val sink = state.boundSink()
        when (input.text) {
            "fail" -> sink.publish(AgentEvent.RunError(input.runId!!, "boom"))
            "stop" -> sink.publish(AgentEvent.RunFinished(input.runId!!, cancelled = true))
            "twice" -> { sink.publish(AgentEvent.RunFinished(input.runId!!)); sink.publish(AgentEvent.RunFinished(input.runId, cancelled = true)) }
            "setup" -> { sink.publish(AgentEvent.RunFinished(input.runId!!, cancelled = true)); input.onSetupFailure!!(IllegalStateException("no model")) }
            "throw" -> error("rejected")
            "during" -> { sink.publish(AgentEvent.RunFinished(input.runId!!, cancelled = true)); during() }
            "setupthrow" -> { sink.publish(AgentEvent.RunFinished(input.runId!!, cancelled = true)); error("exploded") }
            else -> sink.publish(AgentEvent.RunFinished(input.runId!!))
        }
        return ExecutionAcceptance("m-${input.text}")
    }
    override suspend fun cancel() {}
    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
}

private class OldFactory : ExecutionFactory {
    var opened: OldSession? = null
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) = OldSession(state).also { opened = it }
}

private fun TestScope.binding(events: MutableList<HarnessEvent> = mutableListOf(), sink: ExecutionSink = quietSink, lane: HarnessSink = HarnessSink { events += it }) =
    SessionBinding.of(SessionId("s"), sink, lane, { _, _ -> }, backgroundScope)

private suspend fun SessionBinding.open(factory: ExecutionFactory = OldFactory()) = factory.open(BUILT_IN_HARNESS, registration, this)

val PromptBridgeTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("an old session runs under submit and its run ends become turn terminals", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val published = mutableListOf<AgentEvent>()
            val events = mutableListOf<HarnessEvent>()
            val sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) { published += event }
                override suspend fun commit(entries: List<SessionEntry>) {}
            }
            val factory = OldFactory()
            val session = binding(events, sink).open(factory)
            assertIs<PromptBridge>(session)

            val steering = listOf<SessionEntry>(SessionEntry.UserMessage("adjust"))
            assertEquals(ExecutionAcceptance("m-hello"), session.submit(ExecutionInput("hello", runId = RunId("r1")), { steering }))
            assertEquals(ExecutionAcceptance("m-fail"), session.submit(ExecutionInput("fail", runId = RunId("r2")), SteeringSource.None))
            session.submit(ExecutionInput("stop", runId = RunId("r3")), SteeringSource.None)
            runCurrent()

            val old = assertNotNull(factory.opened)
            assertEquals(listOf("hello", "fail", "stop"), old.prompts.map { it.text })
            assertEquals(listOf<List<SessionEntry>>(steering, emptyList(), emptyList()), old.steered)
            assertEquals(listOf<HarnessEvent>(
                HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Completed),
                HarnessEvent.TurnTerminal(RunId("r2"), RunEndOutcome.Failed("boom")),
                HarnessEvent.TurnTerminal(RunId("r3"), RunEndOutcome.Cancelled),
            ), events)
            assertEquals(listOf(
                AgentEvent.RunFinished(RunId("r1")),
                AgentEvent.RunError(RunId("r2"), "boom"),
                AgentEvent.RunFinished(RunId("r3"), cancelled = true),
            ), published)
        }
    }

    test("submit's default delegates to prompt with the runner's steering", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val session = OldSession(ExecutionState(SessionId("s"), sink = quietSink))
            val steering = listOf<SessionEntry>(SessionEntry.UserMessage("adjust"))
            assertEquals(ExecutionAcceptance("m-hi"), session.submit(ExecutionInput("hi", runId = RunId("r")), { steering }))
            assertEquals(listOf<List<SessionEntry>>(steering), session.steered)
        }
    }

    test("a lost connection is reported once as Lost", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val binding = binding(events)
            binding.open()
            binding.state.lost()
            binding.state.lost()
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.Lost("Harness connection lost")), events)
        }
    }

    test("a run's terminal is reported once, even after a late cancelled finish", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            binding(events).open().submit(ExecutionInput("twice", runId = RunId("r1")), SteeringSource.None)
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Completed)), events)
        }
    }

    test("a setup failure ends the run Failed, not Cancelled", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val failures = mutableListOf<String?>()
            binding(events).open().submit(ExecutionInput("setup", runId = RunId("r1"), onSetupFailure = { failures += it.message }), SteeringSource.None)
            runCurrent()
            assertEquals(listOf<String?>("no model"), failures)
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Failed("no model"))), events)
        }
    }

    test("a watched run that is only cancelled still ends Cancelled", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            binding(events).open().submit(ExecutionInput("stop", runId = RunId("r1"), onSetupFailure = {}), SteeringSource.None)
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled)), events)
        }
    }

    test("a stop after the setup failure but during prompt ends Cancelled", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val gate = CompletableDeferred<Unit>()
            val factory = OldFactory()
            val session = binding(events).open(factory)
            val run = launch {
                session.submit(ExecutionInput("setup", runId = RunId("r1"), onSetupFailure = { gate.await() }), SteeringSource.None)
            }
            runCurrent()
            run.cancel()
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled)), events)
        }
    }

    test("the real sink sees an event before its terminal", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val order = mutableListOf<String>()
            val binding = binding(sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) { yield(); order += "sink:${event::class.simpleName}" }
                override suspend fun commit(entries: List<SessionEntry>) {}
            }, lane = { order += "event:${it::class.simpleName}" })
            binding.open().submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
            runCurrent()
            assertEquals(listOf("sink:RunFinished", "event:TurnTerminal"), order)
        }
    }

    test("an exception from prompt passes through submit", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val session = binding(events).open()
            val thrown = assertFailsWith<IllegalStateException> { session.submit(ExecutionInput("throw", runId = RunId("r1")), SteeringSource.None) }
            assertEquals("rejected", thrown.message)
            runCurrent()
            assertEquals(emptyList(), events)
        }
    }

    test("steering already on the input is kept and merged with the runner's", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val own = SessionEntry.UserMessage("own")
            val runner = SessionEntry.UserMessage("runner")
            val session = OldSession(ExecutionState(SessionId("s"), sink = quietSink))
            session.submit(ExecutionInput("hi", runId = RunId("r"), steering = { listOf(own) }), { listOf(runner) })
            assertEquals(listOf<List<SessionEntry>>(listOf(own, runner)), session.steered)
        }
    }

    test("a decorator that delegates with by is still reached through open(binding)", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val wrapped = mutableListOf<String>()
            val inner = OldFactory()
            val decorated = object : ExecutionFactory by inner {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                    val session = inner.open(config, registration, state, broker, scope)
                    return object : ExecutionSession by session {
                        override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { wrapped += input.text; return session.prompt(input) }
                    }
                }
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession =
                    binding.bridge { state, broker, scope -> open(config, registration, state, broker, scope) }
            }
            binding().open(decorated).submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
            assertEquals(listOf("hi"), wrapped)
        }
    }

    test("a by decorator without the overrides is bypassed", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val wrapped = mutableListOf<String>()
            val inner = OldFactory()
            val decorated = object : ExecutionFactory by inner {
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                    val session = inner.open(config, registration, state, broker, scope)
                    return object : ExecutionSession by session {
                        override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { wrapped += input.text; return session.prompt(input) }
                    }
                }
            }
            binding().open(decorated).submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
            assertEquals(emptyList(), wrapped)
        }
    }

    test("a wrapped event lane receives the terminal and Lost", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val wrapped = mutableListOf<HarnessEvent>()
            val base = mutableListOf<HarnessEvent>()
            val binding = binding(base).withEvents { inner -> HarnessSink { wrapped += it; inner.emit(it) } }
            binding.open().submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
            binding.state.lost()
            runCurrent()
            val expected = listOf(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Completed), HarnessEvent.Lost("Harness connection lost"))
            assertEquals(expected, wrapped)
            assertEquals(expected, base)
        }
    }

    test("a ported adapter's binding adds no terminals of its own", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val binding = binding(events)
            binding.state.boundSink().publish(AgentEvent.RunFinished(RunId("r1")))
            binding.state.lost()
            runCurrent()
            assertEquals(emptyList(), events)
        }
    }

    test("bridging one execution twice fails", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val binding = binding()
            binding.open()
            assertFailsWith<IllegalStateException> { binding.open() }
        }
    }

    test("a held cancelled finish keeps Lost behind it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val binding = binding(events)
            val factory = OldFactory()
            val session = binding.open(factory)
            factory.opened!!.during = { binding.state.lost(); runCurrent() }
            session.submit(ExecutionInput("during", runId = RunId("r1"), onSetupFailure = {}), SteeringSource.None)
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled), HarnessEvent.Lost("Harness connection lost")), events)
        }
    }

    test("a publisher cancelled right after it enqueued still has its terminal delivered", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val gate = CompletableDeferred<Unit>()
            val binding = binding(events, lane = { gate.await(); events += it })
            val session = binding.open()
            val run = launch { session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None) }
            runCurrent()
            run.cancel()
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Completed)), events)
        }
    }

    test("a publisher and a close don't wait on a lane that never returns", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val session = binding(lane = { CompletableDeferred<Unit>().await() }).open()
            withTimeout(1_000) {
                session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
                runCurrent()
                session.close()
            }
        }
    }

    test("a lane that fails on one event still gets the next", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val binding = binding(lane = { if (it is HarnessEvent.TurnTerminal) error("lane failed") else events += it })
            val session = binding.open()
            session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
            binding.state.lost()
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.Lost("Harness connection lost")), events)
        }
    }

    test("a lane that reacts to a terminal with broker.lost() doesn't hang", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            lateinit var binding: SessionBinding
            binding = binding(events, lane = { events += it; if (it is HarnessEvent.TurnTerminal) binding.broker.lost() })
            binding.open().submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
            withTimeout(1_000) { runCurrent() }
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Completed), HarnessEvent.Lost("Harness connection lost")), events)
        }
    }

    test("broker.lost() drops a pending ask without resolving it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val published = mutableListOf<AgentEvent>()
            val state = ExecutionState(SessionId("s"), sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) { if (event is AgentEvent.ExecutionPhaseChanged) yield(); published += event }
                override suspend fun commit(entries: List<SessionEntry>) {}
            })
            val broker = ExecutionBroker(state)
            val waiting = async { runCatching { broker.ask(PendingInteraction.Unsupported(InteractionId("w"), "Unsupported")) } }
            runCurrent()
            broker.lost()
            runCurrent()
            assertTrue(waiting.await().isFailure)
            assertEquals(listOf("InteractionRequested", "ExecutionPhaseChanged"), published.map { it::class.simpleName })
        }
    }

    test("a lane that cancels itself on one event doesn't stop the consumer", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val session = binding(lane = { if (it is HarnessEvent.TurnTerminal && it.runId == RunId("r1")) throw kotlinx.coroutines.CancellationException("lane") else events += it }).open()
            session.submit(ExecutionInput("hi", runId = RunId("r1")), SteeringSource.None)
            session.submit(ExecutionInput("hi", runId = RunId("r2")), SteeringSource.None)
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r2"), RunEndOutcome.Completed)), events)
        }
    }

    test("a pending ask still wakes when reporting the loss fails", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val state = ExecutionState(SessionId("s"), sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) { if (event is AgentEvent.ExecutionPhaseChanged) error("sink failed") }
                override suspend fun commit(entries: List<SessionEntry>) {}
            })
            val broker = ExecutionBroker(state)
            val waiting = async { runCatching { broker.ask(PendingInteraction.Unsupported(InteractionId("w"), "Unsupported")) } }
            runCurrent()
            assertFailsWith<IllegalStateException> { broker.lost() }
            runCurrent()
            assertTrue(waiting.await().isFailure)
        }
    }

    test("a stop request ends a run Cancelled even when prompt returns after a setup failure", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val factory = OldFactory()
            val session = binding(events).open(factory)
            factory.opened!!.during = {
                factory.opened!!.prompts.last().onSetupFailure!!(IllegalStateException("no model"))
                session.cancel()
            }
            session.submit(ExecutionInput("during", runId = RunId("r1"), onSetupFailure = {}), SteeringSource.None)
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled)), events)
        }
    }

    test("a prompt that throws without a recorded failure ends the run Failed", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val session = binding(events).open()
            assertFailsWith<IllegalStateException> { session.submit(ExecutionInput("setupthrow", runId = RunId("r1"), onSetupFailure = {}), SteeringSource.None) }
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Failed("exploded"))), events)
        }
    }

    test("Lost settles a held finish without waiting for prompt", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val release = CompletableDeferred<Unit>()
            val binding = binding(events)
            val factory = OldFactory()
            val session = binding.open(factory)
            factory.opened!!.during = { binding.state.lost(); runCurrent(); release.await() }
            val run = launch { session.submit(ExecutionInput("during", runId = RunId("r1"), onSetupFailure = {}), SteeringSource.None) }
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled), HarnessEvent.Lost("Harness connection lost")), events)
            release.complete(Unit)
            run.join()
        }
    }

    test("bridging is atomic and a failed open can be retried", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val binding = binding()
            val failing = object : ExecutionFactory {
                var attempts = 0
                override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
                    if (attempts++ == 0) error("open failed")
                    return OldSession(state)
                }
            }
            assertFailsWith<IllegalStateException> { binding.open(failing) }
            binding.open(failing)
            val other = binding()
            val results = listOf(async { runCatching { other.open() } }, async { runCatching { other.open() } })
            runCurrent()
            assertEquals(1, results.count { it.await().isSuccess })
        }
    }

    test("a lane that throws after recording a terminal isn't offered the run's late finish again", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            var attempts = 0
            val session = binding(lane = { if (it is HarnessEvent.TurnTerminal) { attempts++; error("lane failed") } }).open()
            session.submit(ExecutionInput("twice", runId = RunId("r1")), SteeringSource.None)
            runCurrent()
            assertEquals(1, attempts)
        }
    }

    test("a loss still settles a held finish when the sink throws while reporting it", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val release = CompletableDeferred<Unit>()
            val binding = binding(events, sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) { if (event is AgentEvent.ExecutionPhaseChanged) error("sink failed") }
                override suspend fun commit(entries: List<SessionEntry>) {}
            })
            val factory = OldFactory()
            val session = binding.open(factory)
            factory.opened!!.during = { runCatching { binding.state.lost() }; runCurrent(); release.await() }
            val run = launch { session.submit(ExecutionInput("during", runId = RunId("r1"), onSetupFailure = {}), SteeringSource.None) }
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled), HarnessEvent.Lost("Harness connection lost")), events)
            release.complete(Unit)
            run.join()
        }
    }

    test("a stop after the consumer took the held finish still ends it Cancelled", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val factory = OldFactory()
            val session = binding(events).open(factory)
            factory.opened!!.during = {
                factory.opened!!.prompts.last().onSetupFailure!!(IllegalStateException("no model"))
                runCurrent()
                session.cancel()
            }
            session.submit(ExecutionInput("during", runId = RunId("r1"), onSetupFailure = {}), SteeringSource.None)
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled)), events)
        }
    }

    test("a setup failure recorded after the loss doesn't change the outcome", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val events = mutableListOf<HarnessEvent>()
            val binding = binding(events)
            val factory = OldFactory()
            val session = binding.open(factory)
            factory.opened!!.during = {
                binding.state.lost()
                factory.opened!!.prompts.last().onSetupFailure!!(IllegalStateException("late failure"))
            }
            session.submit(ExecutionInput("during", runId = RunId("r1"), onSetupFailure = {}), SteeringSource.None)
            runCurrent()
            assertEquals(listOf<HarnessEvent>(HarnessEvent.TurnTerminal(RunId("r1"), RunEndOutcome.Cancelled), HarnessEvent.Lost("Harness connection lost")), events)
        }
    }
}
