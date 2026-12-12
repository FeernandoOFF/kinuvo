package kinuvo.server

import kinuvo.testing.fixedSources
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.harness.builtin.NativeExecutionFactory
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.model.ModelTier
import kinuvo.protocol.session.*
import kinuvo.server.tools.ToolService
import kinuvo.testing.harness.ModelScript
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlin.test.*

private val ids = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

private class Scenario(
    val name: String,
    val script: ModelScript.() -> Unit = { reply("done") },
    val setupFails: Boolean = false,
    val callback: Boolean = true,
    val setupSuspends: Boolean = false,
    val cancelMidTurn: Boolean = false,
    val steering: List<SessionEntry> = emptyList(),
    val steeringFails: Boolean = false,
)

private val scenarios = listOf(
    Scenario("a normal turn"),
    Scenario("a tool call", { on { toolCall("missing_tool"); reply("after the tool") } }),
    Scenario("a turn cancelled midway", cancelMidTurn = true),
    Scenario("a setup failure", setupFails = true),
    Scenario("a setup failure without a callback", setupFails = true, callback = false),
    Scenario("a cancel during setup", setupSuspends = true, cancelMidTurn = true),
    Scenario("steering at a safe point", { reply("steered") }, steering = listOf(SessionEntry.UserMessage("adjust"))),
)

private class Run(val hostCalls: IntArray, val execution: ExecutionSession, val sink: List<String>, val lane: List<HarnessEvent>, val trace: List<String>, val script: ModelScript, val gate: CompletableDeferred<Unit>) {
    lateinit var job: Job
    var thrown: Throwable? = null
    val prompts get() = script.prompts.map { it.toString() }
}

/** Starts one run of [scenario] on the legacy path, or the ported one; [lane] sees the ported lane's events before the run's own log does. */
private suspend fun TestScope.start(scenario: Scenario, ported: Boolean, lane: HarnessSink = HarnessSink {}, beforeSink: suspend (AgentEvent) -> Unit = {}, afterSink: suspend (AgentEvent) -> Unit = {}): Run {
    val fixture = RuntimeFixture()
    val gate = CompletableDeferred<Unit>()
    val script = ModelScript().apply(scenario.script)
    if (scenario.cancelMidTurn && !scenario.setupSuspends) script.on { reply("never", after = gate) }
    val service = ToolService(emptyList())
    val hostCalls = intArrayOf(0)
    val host = object : NativeHarnessHost {
        override val sources = fixedSources()
        override suspend fun run(agentId: AgentId, sessionId: SessionId, input: ExecutionInput): NativeRun {
            hostCalls[0]++
            if (scenario.setupSuspends) awaitCancellation()
            if (scenario.setupFails) error("no model")
            return NativeRun(fixture.agent, fixture.store, ModelSelection(fixture.agent.config, null), service, service, profile = ModelProfile.of(ModelTier.Frontier))
        }
        override suspend fun reflection(agentId: AgentId, sessionId: SessionId): NativeReflection = error("No Reflection")
    }
    val factory = NativeExecutionFactory(host, modelFactory = { script.model })
    val sinkLog = mutableListOf<String>()
    val laneLog = mutableListOf<HarnessEvent>()
    val trace = mutableListOf<String>()
    val recording = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) { beforeSink(event); val line = ids.replace(event.toString(), "<id>"); sinkLog += line; trace += "sink:$line"; afterSink(event) }
        override suspend fun commit(entries: List<SessionEntry>) {}
    }
    val sessionId = fixture.transcripts.createSession(fixture.agent.id, "").id
    val registration = builtInRegistration(fixture.agent)
    val input = ExecutionInput("start", runId = RunId("run"),
        onSetupFailure = if (scenario.setupFails && scenario.callback) { _ -> trace += "callback" } else null,
        steering = if (ported) ({ emptyList() }) else ({ if (scenario.steeringFails) error("steering failed") else scenario.steering }))
    val steering = SteeringSource { if (scenario.steeringFails) error("steering failed") else scenario.steering }
    val execution = if (ported) {
        val events = HarnessSink { trace += "lane:${it::class.simpleName}"; laneLog += it; lane.emit(it) }
        factory.open(BUILT_IN_HARNESS, registration, SessionBinding.of(sessionId, recording, events, { _, _ -> }, backgroundScope))
    } else {
        val state = ExecutionState(sessionId, sink = recording)
        factory.open(BUILT_IN_HARNESS, registration, state, ExecutionBroker(state), backgroundScope)
    }
    val run = Run(hostCalls, execution, sinkLog, laneLog, trace, script, gate)
    run.job = launch {
        try { if (ported) execution.submit(input, steering) else execution.prompt(input) } catch (e: Throwable) { run.thrown = e; if (e is kotlinx.coroutines.CancellationException) throw e }
    }
    runCurrent()
    return run
}

private suspend fun TestScope.finish(run: Run, scenario: Scenario): Run {
    if (scenario.cancelMidTurn) { run.execution.cancel(); run.gate.complete(Unit) }
    run.job.join()
    return run
}

private fun terminals(lane: List<HarnessEvent>) = lane.filterIsInstance<HarnessEvent.TurnTerminal>()

val BuiltInSubmitParityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    for (scenario in scenarios) {
        test("legacy prompt and submit publish the same Session events for ${scenario.name}", testConfig = TestConfig.testScope(true)) {
            with(testScope) {
                val legacy = finish(start(scenario, ported = false), scenario)
                val ported = finish(start(scenario, ported = true), scenario)
                assertTrue(legacy.sink.isNotEmpty())
                assertEquals(legacy.sink, ported.sink)
                assertEquals(emptyList(), legacy.lane)
                assertEquals(legacy.trace.filter { it == "callback" }, ported.trace.filter { it == "callback" })
                assertEquals(HarnessEvent.TurnStarted(RunId("run")), ported.lane.first())
                val terminal = terminals(ported.lane).single()
                assertEquals(ported.lane.last(), terminal)
                val completion = legacy.sink.last()
                assertEquals(when {
                    scenario.setupFails -> RunEndOutcome.Failed("no model")
                    "cancelled=true" in completion -> RunEndOutcome.Cancelled
                    completion.startsWith("RunError") -> RunEndOutcome.Failed(completion.substringAfter("message=").removeSuffix(")"))
                    else -> RunEndOutcome.Completed
                }, terminal.outcome)
                val brackets = { line: String -> line.startsWith("RunStarted") || line.startsWith("RunFinished") || line.startsWith("RunError") }
                val outputs = ported.lane.filterIsInstance<HarnessEvent.Output>().map { ids.replace(it.event.toString(), "<id>") }
                assertEquals(legacy.sink.filterNot(brackets), outputs)
                if (scenario.steering.isNotEmpty()) {
                    assertTrue(legacy.prompts.any { "adjust" in it })
                    assertTrue(ported.prompts.any { "adjust" in it })
                }
            }
        }
    }

    test("a setup failure traces sink, lane and callback in one order", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val scenario = Scenario("setup", setupFails = true)
            val run = finish(start(scenario, ported = true), scenario)
            assertEquals(listOf(
                "sink:RunStarted(runId=run)", "lane:TurnStarted", "sink:RunFinished(runId=run, cancelled=true)", "lane:TurnTerminal", "callback",
            ), run.trace)
        }
    }

    test("a stop while the lane is suspended at TurnStarted still ends the run once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("normal"), ported = true, lane = { if (it is HarnessEvent.TurnStarted) release.await() })
            run.job.cancel()
            runCurrent()
            release.complete(Unit)
            run.job.join()
            assertEquals(listOf(RunEndOutcome.Cancelled), terminals(run.lane).map { it.outcome })
            assertEquals(1, run.sink.count { it.startsWith("RunFinished") && "cancelled=true" in it })
        }
    }

    test("a stop after the loop ended can't drop or repeat the terminal", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("normal"), ported = true, lane = { if (it is HarnessEvent.TurnTerminal) release.await() })
            run.job.cancel()
            runCurrent()
            release.complete(Unit)
            run.job.join()
            assertEquals(1, terminals(run.lane).size)
            assertEquals(1, run.sink.count { it.startsWith("RunFinished") })
        }
    }

    test("a stop that lands right after the sink got its finish keeps one completion", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val run = start(Scenario("normal"), ported = true, afterSink = { if (it is AgentEvent.RunFinished) currentCoroutineContext().job.cancel() })
            run.job.join()
            assertEquals(1, run.sink.count { it.startsWith("RunFinished") })
            assertEquals(RunEndOutcome.Completed, terminals(run.lane).single().outcome)
        }
    }

    test("a lane that never returns can't hold a stopped turn once the session is closed", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val run = start(Scenario("normal"), ported = true, lane = { awaitCancellation() })
            run.job.cancel()
            runCurrent()
            run.execution.close()
            run.job.join()
            assertTrue(terminals(run.lane).all { it.outcome == RunEndOutcome.Cancelled })
        }
    }

    test("a lane that fails doesn't change what the Session sink gets", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val scenario = Scenario("a tool call", { on { toolCall("missing_tool"); reply("after the tool") } })
            val legacy = finish(start(scenario, ported = false), scenario)
            val ported = finish(start(scenario, ported = true, lane = { error("lane failed") }), scenario)
            assertEquals(legacy.sink, ported.sink)
            assertNull(ported.thrown)
        }
    }

    test("an exception past setup ends the lane Failed and still propagates", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val scenario = Scenario("sink fails")
            val run = start(scenario, ported = true, afterSink = { if (it is AgentEvent.TextMessageContent) error("sink failed") })
            run.job.join()
            assertEquals("sink failed", run.thrown?.message)
            assertEquals(RunEndOutcome.Failed("sink failed"), terminals(run.lane).single().outcome)
        }
    }

    test("a Reflection doesn't run under a ported session", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val run = start(Scenario("normal"), ported = true)
            run.job.join()
            val input = ExecutionInput("", kind = RunKind.Reflection(object : ReflectionTurn {
                override val stages = emptyList<String>()
                override suspend fun prepare(stage: String): ReflectionStep? = null
                override fun failed(message: String) {}
                override fun measured(metrics: kinuvo.protocol.usage.RequestMetrics) {}
            }))
            assertFailsWith<IllegalArgumentException> { run.execution.submit(input, SteeringSource.None) }
        }
    }

    test("a sink that fails on the cancelled finish still gets a Cancelled lane terminal", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val scenario = Scenario("cancelled", cancelMidTurn = true)
            val run = start(scenario, ported = true, afterSink = { if (it is AgentEvent.RunFinished && it.cancelled) error("sink failed") })
            finish(run, scenario)
            assertEquals(listOf(RunEndOutcome.Cancelled), terminals(run.lane).map { it.outcome })
        }
    }

    test("a stop while the sink is suspended before recording RunStarted ends the run Cancelled once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("normal"), ported = true, beforeSink = { if (it is AgentEvent.RunStarted) release.await() })
            run.job.cancel()
            runCurrent()
            release.complete(Unit)
            run.job.join()
            assertEquals(listOf("RunStarted(runId=run)", "RunFinished(runId=run, cancelled=true)"), run.sink)
            assertEquals(listOf(RunEndOutcome.Cancelled), terminals(run.lane).map { it.outcome })
        }
    }

    test("a stop while the sink is suspended before recording RunFinished keeps that one completion", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("normal"), ported = true, beforeSink = { if (it is AgentEvent.RunFinished) release.await() })
            run.job.cancel()
            runCurrent()
            release.complete(Unit)
            run.job.join()
            assertEquals(1, run.sink.count { it.startsWith("RunFinished") })
            assertTrue(run.sink.last() == "RunFinished(runId=run, cancelled=false)")
            assertEquals(listOf(RunEndOutcome.Completed), terminals(run.lane).map { it.outcome })
        }
    }

    test("a stop during RunStarted ends the run Cancelled without setting it up", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("setup", setupFails = true), ported = true, beforeSink = { if (it is AgentEvent.RunStarted) release.await() })
            run.execution.cancel()
            release.complete(Unit)
            run.job.join()
            assertEquals(0, run.hostCalls[0])
            assertEquals(listOf("RunStarted(runId=run)", "RunFinished(runId=run, cancelled=true)"), run.sink)
            assertEquals(listOf(RunEndOutcome.Cancelled), terminals(run.lane).map { it.outcome })
            assertFalse("callback" in run.trace)
        }
    }

    test("a sink that cancels itself after recording RunError gets no second terminal", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val scenario = Scenario("a tool call", { on { toolCall("missing_tool"); reply("after the tool") } })
            val run = start(scenario, ported = true, afterSink = { if (it is AgentEvent.RunError) throw kotlinx.coroutines.CancellationException("sink cancelled") })
            run.job.join()
            assertEquals(1, run.sink.count { it.startsWith("RunError") })
            assertEquals(0, run.sink.count { it.startsWith("RunFinished") })
            assertIs<IllegalStateException>(run.thrown)
            assertTrue(terminals(run.lane).single().outcome is RunEndOutcome.Failed)
        }
    }
}
