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
    val inputSteering: List<SessionEntry> = emptyList(),
    val failure: String? = null,
    val steeringFails: Boolean = false,
    val tools: List<kinuvo.server.plugin.Tool> = emptyList(),
)

private val scenarios = listOf(
    Scenario("a normal turn"),
    Scenario("a tool call", { on { toolCall("missing_tool"); reply("after the tool") } }, failure = "Stopped: the model kept repeating a tool call that failed"),
    Scenario("a turn cancelled midway", cancelMidTurn = true),
    Scenario("a setup failure", setupFails = true),
    Scenario("a setup failure without a callback", setupFails = true, callback = false),
    Scenario("a cancel during setup", setupSuspends = true, cancelMidTurn = true),
    Scenario("steering at a safe point", { reply("steered") }, steering = listOf(SessionEntry.UserMessage("adjust"))),
    Scenario("steering passed with the input", { reply("steered") }, inputSteering = listOf(SessionEntry.UserMessage("adjust"))),
)

private class Run(val hostCalls: IntArray, val execution: ExecutionSession, val sink: List<String>, val lane: List<HarnessEvent>, val trace: List<String>, val script: ModelScript, val gate: CompletableDeferred<Unit>, val stored: List<SessionEntry>) {
    lateinit var job: Job
    var thrown: Throwable? = null
    val prompts get() = script.prompts.map { it.toString() }
}

/** Starts one run of [scenario]; [lane] sees the lane's events before the run's own log does. */
private suspend fun TestScope.start(scenario: Scenario, lane: HarnessSink = HarnessSink {}, beforeSink: suspend (AgentEvent) -> Unit = {}, afterSink: suspend (AgentEvent) -> Unit = {}): Run {
    val fixture = RuntimeFixture()
    val gate = CompletableDeferred<Unit>()
    val script = ModelScript().apply(scenario.script)
    if (scenario.cancelMidTurn && !scenario.setupSuspends) script.on { reply("never", after = gate) }
    val service = ToolService(scenario.tools)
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
    val storeLog = mutableListOf<SessionEntry>()
    val recording = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) { beforeSink(event); val line = ids.replace(event.toString(), "<id>"); sinkLog += line; trace += "sink:$line"; afterSink(event) }
        override suspend fun commit(entries: List<SessionEntry>) {}
    }
    val sessionId = fixture.transcripts.createSession(fixture.agent.id, "").id
    val registration = builtInRegistration(fixture.agent)
    val input = ExecutionInput("start", runId = RunId("run"),
        onSetupFailure = if (scenario.setupFails && scenario.callback) { _ -> trace += "callback" } else null,
        steering = { scenario.inputSteering })
    val steering = SteeringSource { if (scenario.steeringFails) error("steering failed") else scenario.steering }
    val events = HarnessSink { trace += "lane:${it::class.simpleName}"; laneLog += it; lane.emit(it) }
    val store = RunStore { _, entries -> entries.forEach { fixture.store.append(fixture.agent.id, sessionId, it) }; storeLog += entries }
    val execution = factory.open(BUILT_IN_HARNESS, registration, SessionBinding.of(sessionId, recording, events, store, backgroundScope))
    val run = Run(hostCalls, execution, sinkLog, laneLog, trace, script, gate, storeLog)
    run.job = launch {
        try { execution.submit(input, steering) } catch (e: Throwable) { run.thrown = e; if (e is kotlinx.coroutines.CancellationException) throw e }
    }
    runCurrent()
    return run
}

private suspend fun TestScope.finish(run: Run, scenario: Scenario): Run {
    if (scenario.cancelMidTurn) { run.execution.cancel(); run.gate.complete(Unit) }
    run.job.join()
    return run
}

private fun isEnd(line: String) = line.startsWith("RunFinished") || line.startsWith("RunError")

private fun terminals(lane: List<HarnessEvent>) = lane.filterIsInstance<HarnessEvent.TurnTerminal>()

val BuiltInSubmitParityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    for (scenario in scenarios) {
        test("submit publishes the Session events and the lane's terminal for ${scenario.name}", testConfig = TestConfig.testScope(true)) {
            with(testScope) {
                val run = finish(start(scenario), scenario)
                assertEquals("RunStarted(runId=run)", run.sink.first())
                assertEquals(if (scenario.setupFails && scenario.callback) listOf("callback") else emptyList(), run.trace.filter { it == "callback" })
                assertEquals(HarnessEvent.TurnStarted(RunId("run")), run.lane.first())
                val terminal = terminals(run.lane).single()
                assertEquals(run.lane.last(), terminal)
                assertEquals(when {
                    scenario.setupFails -> RunEndOutcome.Failed("no model")
                    scenario.cancelMidTurn -> RunEndOutcome.Cancelled
                    scenario.failure != null -> RunEndOutcome.Failed(scenario.failure)
                    else -> RunEndOutcome.Completed
                }, terminal.outcome)
                val brackets = { line: String -> line.startsWith("RunStarted") || line.startsWith("RunFinished") || line.startsWith("RunError") }
                val outputs = run.lane.filterIsInstance<HarnessEvent.Output>().map { ids.replace(it.event.toString(), "<id>") }
                assertEquals(run.sink.filterNot(brackets), outputs)
                assertTrue(run.sink.none(::isEnd), "the runner publishes the turn's client terminal")
                assertEquals(!scenario.setupFails && !scenario.setupSuspends, terminal.usage != null)
                if (scenario.steering.isNotEmpty() || scenario.inputSteering.isNotEmpty()) assertTrue(run.prompts.any { "adjust" in it })
            }
        }
    }

    test("a setup failure traces sink, lane and callback in one order", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val scenario = Scenario("setup", setupFails = true)
            val run = finish(start(scenario), scenario)
            assertEquals(listOf(
                "sink:RunStarted(runId=run)", "lane:TurnStarted", "lane:TurnTerminal", "callback",
            ), run.trace)
        }
    }

    test("a stop while the lane is suspended at TurnStarted still ends the run once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("normal"), lane = { if (it is HarnessEvent.TurnStarted) release.await() })
            run.job.cancel()
            runCurrent()
            release.complete(Unit)
            run.job.join()
            assertEquals(listOf(RunEndOutcome.Cancelled), terminals(run.lane).map { it.outcome })
            assertEquals(0, run.sink.count { it.startsWith("RunFinished") })
        }
    }

    test("a stop after the loop ended can't drop or repeat the terminal", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("normal"), lane = { if (it is HarnessEvent.TurnTerminal) release.await() })
            run.job.cancel()
            runCurrent()
            release.complete(Unit)
            run.job.join()
            assertEquals(1, terminals(run.lane).size)
            assertEquals(0, run.sink.count { it.startsWith("RunFinished") })
        }
    }

    test("a lane that never returns can't hold a stopped turn once the session is closed", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val run = start(Scenario("normal"), lane = { awaitCancellation() })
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
            val baseline = finish(start(scenario), scenario)
            val failing = finish(start(scenario, lane = { error("lane failed") }), scenario)
            assertEquals(baseline.sink, failing.sink)
            assertNull(failing.thrown)
        }
    }

    test("an exception past setup ends the lane Failed and still propagates", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val scenario = Scenario("sink fails")
            val run = start(scenario, afterSink = { if (it is AgentEvent.TextMessageContent) error("sink failed") })
            run.job.join()
            assertEquals("sink failed", run.thrown?.message)
            assertEquals(RunEndOutcome.Failed("sink failed"), terminals(run.lane).single().outcome)
        }
    }

    test("a turn writes through its run's store", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val run = start(Scenario("a tool call", { on { toolCall("missing_tool"); reply("after the tool") } }))
            run.job.join()
            assertTrue(run.stored.any { it is SessionEntry.UserMessage })
            assertTrue(run.stored.any { it is SessionEntry.Measurement })
            assertTrue(run.stored.any { it is SessionEntry.ToolResult })
        }
    }

    test("a tool call runs for its run, and its Server writes go through the run's store", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val calling = mutableListOf<RunId?>()
            val tool = object : kinuvo.server.plugin.Tool {
                override val descriptor = kinuvo.server.plugin.toolSpec("caller", "Calls from a run")
                override suspend fun execute(args: kotlinx.serialization.json.JsonObject): String {
                    val run = currentCoroutineContext()[CallingRun.Key]
                    calling += run?.runId
                    run?.store?.append(run.runId, listOf(SessionEntry.Notice("taken", "sub_agent_taken", "")))
                    return "ok"
                }
            }
            val run = start(Scenario("a caller", { on { toolCall("caller"); reply("after") } }, tools = listOf(tool)))
            run.job.join()
            assertEquals(listOf<RunId?>(RunId("run")), calling)
            assertTrue(run.stored.any { it is SessionEntry.Notice && it.id == "taken" })
        }
    }

    test("a stop while the sink is suspended before recording RunStarted ends the run Cancelled once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("normal"), beforeSink = { if (it is AgentEvent.RunStarted) release.await() })
            run.job.cancel()
            runCurrent()
            release.complete(Unit)
            run.job.join()
            assertEquals(listOf("RunStarted(runId=run)"), run.sink)
            assertEquals(listOf(RunEndOutcome.Cancelled), terminals(run.lane).map { it.outcome })
        }
    }

    test("a stop during RunStarted ends the run Cancelled without setting it up", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val release = CompletableDeferred<Unit>()
            val run = start(Scenario("setup", setupFails = true), beforeSink = { if (it is AgentEvent.RunStarted) release.await() })
            run.execution.cancel()
            release.complete(Unit)
            run.job.join()
            assertEquals(0, run.hostCalls[0])
            assertEquals(listOf("RunStarted(runId=run)"), run.sink)
            assertEquals(listOf(RunEndOutcome.Cancelled), terminals(run.lane).map { it.outcome })
            assertFalse("callback" in run.trace)
        }
    }
}
