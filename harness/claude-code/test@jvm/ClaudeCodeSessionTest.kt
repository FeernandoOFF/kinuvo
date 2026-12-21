@file:RealTime

package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessSink
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.testing.RealTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val DEADLINE_MILLIS = 60_000L

private class SessionRig(previous: String? = null, private val env: Map<String, String> = emptyMap(), stopTimeoutMillis: Long = 3_000) {
    val dir: File = Files.createTempDirectory("claude-session").toFile()
    val journal = File(dir, "journal")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val events = MutableStateFlow<List<HarnessEvent>>(emptyList())
    val timeline = mutableListOf<String>()
    val launches = mutableListOf<List<String>>()
    private var referenced: String? = previous

    private val launcher = ClaudeCodeLauncher { command, cwd, environment ->
        launches += command
        val resume = command.indexOf("--resume").takeIf { it >= 0 }?.let { command[it + 1] }.orEmpty()
        val java = File(System.getProperty("java.home"), "bin/java").path
        processLauncher(Dispatchers.IO).start(
            listOf(java, "-cp", System.getProperty("java.class.path"), "kinuvo.harness.claudecode.FakeClaudeCliKt", "session"),
            cwd, environment + env + mapOf("FAKE_JOURNAL" to journal.path, "FAKE_RESUME" to resume),
        )
    }
    private val factory = ClaudeCodeExecutionFactory(Dispatchers.IO, launcher = launcher, stopTimeoutMillis = stopTimeoutMillis)
    private val sink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) {}
        override suspend fun commit(entries: List<SessionEntry>) {}
    }
    val binding = SessionBinding.of(
        SessionId("s"), sink,
        HarnessSink { event -> synchronized(timeline) { timeline += event::class.simpleName.orEmpty() }; events.update { it + event } },
        { _, _ -> }, scope, initial = ExecutionSnapshot(SessionId("s"), externalSessionId = previous),
        changed = { snapshot -> if (snapshot.externalSessionId != referenced) { referenced = snapshot.externalSessionId; synchronized(timeline) { timeline += "reference:$referenced" } } },
    )

    suspend fun open(): ExecutionSession = factory.open(
        HarnessConnection("c", "Claude", ExecutionConnection.Acp(emptyList())),
        AgentRegistration(AgentId("a"), "Agent", "c", cwd = dir.absolutePath),
        binding,
    )

    suspend fun send(session: ExecutionSession, prompt: String, run: String, instructions: String? = null) =
        session.submit(ExecutionInput(prompt, runId = RunId(run), instructions = instructions), SteeringSource.None)

    suspend fun until(description: String, condition: (List<HarnessEvent>) -> Boolean): List<HarnessEvent> =
        withTimeout(DEADLINE_MILLIS) { events.first(condition) }

    suspend fun journalHas(line: String) = withTimeout(DEADLINE_MILLIS) { while (!journalLines().any { it.startsWith(line) }) delay(10) }

    fun journalLines() = if (journal.exists()) journal.readLines() else emptyList()

    fun terminals() = events.value.filterIsInstance<HarnessEvent.TurnTerminal>()
    fun lost() = events.value.filterIsInstance<HarnessEvent.Lost>()
    fun commits() = events.value.filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries }

    suspend fun finish(session: ExecutionSession?) {
        session?.close()
        scope.cancel()
        dir.deleteRecursively()
    }
}

private suspend fun withSession(rig: SessionRig = SessionRig(), block: suspend (SessionRig, ExecutionSession) -> Unit) {
    var session: ExecutionSession? = null
    try {
        withTimeout(DEADLINE_MILLIS) { session = rig.open().also { block(rig, it) } }
    } finally {
        rig.finish(session)
    }
}

val ClaudeCodeSessionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("two turns run on one process, each reporting its start, output, commit and one terminal") {
        withSession { rig, session ->
            rig.send(session, "say-hello", "r1")
            rig.until("first terminal") { rig.terminals().size == 1 }
            rig.send(session, "say-second", "r2")
            rig.until("second terminal") { rig.terminals().size == 2 }
            assertEquals(1, rig.launches.size)
            assertEquals(listOf("r1", "r2"), rig.terminals().map { it.runId.value })
            assertEquals(RunEndOutcome.Completed, rig.terminals()[0].outcome)
            assertEquals(RunUsage(14, 4), rig.terminals()[0].usage)
            val kinds = rig.events.value.map { it::class.simpleName }
            assertEquals(listOf("TurnStarted", "Output", "Output", "Output", "Commit", "TurnTerminal", "TurnStarted"), kinds.take(7))
            assertEquals(listOf("Hi there", "Second done"), rig.commits().filterIsInstance<SessionEntry.AssistantMessage>().map { it.text })
            assertTrue(rig.lost().isEmpty())
            assertEquals(listOf("--include-partial-messages"), rig.launches[0].filter { it == "--include-partial-messages" })
            assertFalse("--resume" in rig.launches[0])
        }
    }

    test("the first session id is persisted before any content, and only once") {
        withSession { rig, session ->
            rig.send(session, "say-hello", "r1")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            val timeline = synchronized(rig.timeline) { rig.timeline.toList() }
            assertEquals("reference:fake-session-1", timeline.first { it.startsWith("reference") })
            assertTrue(timeline.indexOf("reference:fake-session-1") < timeline.indexOf("Commit"))
            assertEquals(1, timeline.count { it.startsWith("reference") })
            assertEquals("fake-session-1", rig.binding.state.snapshot().externalSessionId)
        }
    }

    test("a bound CLI session resumes with its id and keeps it") {
        withSession(SessionRig(previous = "old-session")) { rig, session ->
            rig.send(session, "say-hello", "r1", instructions = "Be brief")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertEquals("old-session", rig.launches.single().let { it[it.indexOf("--resume") + 1] })
            assertEquals("old-session", rig.binding.state.snapshot().externalSessionId)
            assertFalse(rig.timeline.any { it.startsWith("reference") })
            assertFalse(rig.journalLines().any { "kinuvo_context" in it })
        }
    }

    test("a new conversation's first prompt carries the instructions once") {
        withSession { rig, session ->
            rig.send(session, "say-hello", "r1", instructions = "Be brief")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            rig.send(session, "say-second", "r2", instructions = "Be brief")
            rig.until("terminal") { rig.terminals().size == 2 }
            assertEquals(listOf(true, false), rig.journalLines().filter { it.startsWith("input:") }.map { "kinuvo_context" in it })
        }
    }

    test("a resumed CLI that reports another session id loses the generation with no terminal") {
        withSession(SessionRig(previous = "old-session", env = mapOf("FAKE_SESSION_ID" to "other"))) { rig, session ->
            assertFailsWith<IllegalStateException> { rig.send(session, "say-hello", "r1") }
            rig.until("lost") { rig.lost().size == 1 }
            assertTrue(rig.terminals().isEmpty())
            assertFailsWith<ExecutionRejected> { rig.send(session, "say-second", "r2") }
        }
    }

    test("a tool call the fixed deny blocks comes back as an error result and the run completes") {
        withSession { rig, session ->
            rig.send(session, "use-tool", "r1")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            val outputs = rig.events.value.filterIsInstance<HarnessEvent.Output>().map { it.event }
            assertEquals(1, outputs.count { it is AgentEvent.ToolCallStart })
            assertEquals(true, outputs.filterIsInstance<AgentEvent.ToolCallResult>().single().isError)
            assertEquals(RunEndOutcome.Completed, rig.terminals().single().outcome)
            assertEquals(listOf("hook:deny"), rig.journalLines().filter { it.startsWith("hook:") })
            val result = rig.commits().filterIsInstance<SessionEntry.ToolResult>().single()
            assertEquals("Bash", result.name)
            assertTrue(result.isError)
        }
    }

    test("an error result fails the run but keeps the process for the next turn") {
        withSession { rig, session ->
            rig.send(session, "do-fail", "r1")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertIs<RunEndOutcome.Failed>(rig.terminals().single().outcome)
            rig.send(session, "say-second", "r2")
            rig.until("terminal") { rig.terminals().size == 2 }
            assertEquals(RunEndOutcome.Completed, rig.terminals()[1].outcome)
            assertEquals(1, rig.launches.size)
        }
    }

    test("the process ending mid-turn is a loss with no terminal, and nothing is admitted afterwards") {
        withSession { rig, session ->
            val submit = async { runCatching { rig.send(session, "do-crash", "r1") } }
            rig.until("lost") { rig.lost().size == 1 }
            assertTrue(rig.terminals().isEmpty())
            assertTrue(submit.await().isSuccess)
            assertFailsWith<ExecutionRejected> { rig.send(session, "say-second", "r2") }
            assertEquals(1, rig.events.value.count { it is HarnessEvent.Lost })
        }
    }

    test("a result before the end of output gets its terminal, then the loss") {
        withSession { rig, session ->
            rig.send(session, "result-then-eof", "r1")
            rig.until("lost") { rig.lost().size == 1 }
            assertEquals(listOf("TurnStarted", "Commit", "TurnTerminal", "Lost"), rig.events.value.map { it::class.simpleName })
        }
    }

    test("a stop interrupts, drains to the result and ends cancelled with an interrupted notice; the next turn works") {
        withSession { rig, session ->
            val submit = async { rig.send(session, "go-slow", "r1") }
            rig.until("partial text") { events -> events.any { it is HarnessEvent.Output && it.event is AgentEvent.TextMessageContent } }
            session.cancel()
            session.cancel()
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            submit.await()
            assertEquals(RunEndOutcome.Cancelled, rig.terminals().single().outcome)
            assertEquals(1, rig.journalLines().count { it == "interrupt" })
            val notice = rig.commits().filterIsInstance<SessionEntry.Notice>().single()
            assertEquals("interrupted", notice.code)
            assertEquals(listOf("Working"), notice.draft.map { (it as SessionEntry.AssistantMessage).text })
            rig.send(session, "say-second", "r2")
            rig.until("terminal") { rig.terminals().size == 2 }
            assertEquals(RunEndOutcome.Completed, rig.terminals()[1].outcome)
        }
    }

    test("a turn the CLI has shown no output for is not accepted, and a stop's result accepts it") {
        withSession { rig, session ->
            val submit = async { rig.send(session, "stay-silent", "r1") }
            rig.journalHas("init-sent")
            rig.until("started") { events -> events.any { it is HarnessEvent.TurnStarted } }
            assertFalse(submit.isCompleted)
            session.cancel()
            submit.await()
            assertEquals(RunEndOutcome.Cancelled, rig.terminals().single().outcome)
        }
    }

    test("an interrupt that is only acknowledged ends in a kill and a loss, with no terminal") {
        withSession(SessionRig(env = mapOf("FAKE_INTERRUPT" to "ack-only"), stopTimeoutMillis = 300)) { rig, session ->
            val submit = async { runCatching { rig.send(session, "go-slow", "r1") } }
            rig.until("partial text") { events -> events.any { it is HarnessEvent.Output } }
            session.cancel()
            rig.until("lost") { rig.lost().size == 1 }
            assertTrue(rig.terminals().isEmpty())
            assertTrue(submit.await().isSuccess)
        }
    }

    test("a submit cancelled right after it reserved its run still ends the run exactly once") {
        withSession { rig, session ->
            val submit = async { runCatching { rig.send(session, "say-hello", "r1") } }
            rig.until("started") { events -> events.any { it is HarnessEvent.TurnStarted } }
            submit.cancel()
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            submit.join()
            rig.send(session, "say-second", "r2")
            rig.until("second terminal") { rig.terminals().size == 2 }
            assertEquals(listOf("r1", "r2"), rig.terminals().map { it.runId.value })
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("the process is launched without tools or settings") {
        withSession { rig, _ ->
            val argv = rig.launches.single()
            assertEquals("", argv[argv.indexOf("--tools") + 1])
            assertEquals("", argv[argv.indexOf("--setting-sources") + 1])
        }
    }

    test("input a session cannot take is rejected before anything is sent") {
        withSession { rig, session ->
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput("hi"), SteeringSource.None) }
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput("hi", runId = RunId("r"), options = mapOf("mode" to "plan")), SteeringSource.None) }
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput(" ", runId = RunId("r")), SteeringSource.None) }
            assertTrue(rig.events.value.isEmpty())
            assertTrue(rig.journalLines().isEmpty())
            assertFailsWith<IllegalStateException> { session.answer(kinuvo.protocol.approval.InteractionId("x"), kinuvo.protocol.approval.InteractionAnswer.Questions()) }
            assertFalse(session.setOption("mode", "plan"))
        }
    }

    test("initialize that is not confirmed refuses the open and leaves nothing running") {
        val rig = SessionRig(env = mapOf("FAKE_NO_HOOKS" to "1"))
        try {
            withTimeout(DEADLINE_MILLIS) { assertFailsWith<ClaudeCodeInitializeRefused> { rig.open() } }
            assertTrue(rig.events.value.isEmpty())
        } finally {
            rig.finish(null)
        }
    }

    test("close is repeatable and the session admits nothing afterwards") {
        withSession { rig, session ->
            session.close()
            session.close()
            assertFailsWith<ExecutionRejected> { rig.send(session, "say-hello", "r1") }
        }
    }

    test("the factory declares unproven gates and the capabilities it can honor") {
        val factory = ClaudeCodeExecutionFactory(Dispatchers.IO)
        assertEquals(HarnessGates.Unproven, factory.gates(HarnessConnection("c", "C", ExecutionConnection.Acp(emptyList()))))
        withSession { _, session ->
            assertTrue(session.capabilities.resume && session.capabilities.cancel)
            assertFalse(session.capabilities.approvals || session.capabilities.questions || session.capabilities.mcp || session.acceptsMcp)
        }
    }
}
