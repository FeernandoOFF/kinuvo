@file:RealTime

package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessSink
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.HarnessVerdict
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.testing.RealTime
import kinuvo.testing.onlyIfEnv
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val MARKER = "LIVE-MARKER-7431"
private const val DEADLINE_MILLIS = 120_000L

/** The production factory and launch profile against the installed `claude` CLI, in a temp directory with `haiku`; every test costs a few cents. */
private class LiveRig(private val previous: String? = null, val dir: File = Files.createTempDirectory("claude-live").toFile(), readVerdict: HarnessVerdict = HarnessVerdict.Ask) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val events = MutableStateFlow<List<HarnessEvent>>(emptyList())
    val bashCalls = AtomicInteger()
    private val policy = HarnessPolicy { _, _, _, call ->
        when (call.native?.category) {
            HarnessToolCategory.Read -> readVerdict
            HarnessToolCategory.Execute -> { bashCalls.incrementAndGet(); HarnessVerdict.Allow }
            else -> HarnessVerdict.Deny("Not part of the live check")
        }
    }
    private val factory = ClaudeCodeExecutionFactory(Dispatchers.IO, policy, ClaudeCodeLaunchOptions(model = "haiku"))
    private val sink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) {}
        override suspend fun commit(entries: List<SessionEntry>) {}
    }
    val binding = SessionBinding.of(
        SessionId("s"), sink, HarnessSink { event -> events.update { it + event } }, { _, _ -> }, scope,
        initial = ExecutionSnapshot(SessionId("s"), externalSessionId = previous),
    )

    init { dir.mkdirs(); File(dir, "a.txt").writeText(MARKER) }

    suspend fun open(): ExecutionSession = withTimeout(DEADLINE_MILLIS) {
        // The factory ignores the connection record until Claude Code has its own variant.
        factory.open(HarnessConnection("c", "Claude", ExecutionConnection.Acp(emptyList())), AgentRegistration(AgentId("a"), "Agent", "c", cwd = dir.canonicalPath), binding)
    }

    suspend fun send(session: ExecutionSession, prompt: String, run: String) {
        session.submit(ExecutionInput(prompt, runId = RunId(run)), SteeringSource.None)
    }

    suspend fun terminal(count: Int = 1): List<HarnessEvent.TurnTerminal> = withTimeout(DEADLINE_MILLIS) {
        events.first { list -> list.count { it is HarnessEvent.TurnTerminal } >= count }.filterIsInstance<HarnessEvent.TurnTerminal>()
    }

    suspend fun pending() = withTimeout(DEADLINE_MILLIS) {
        while (binding.state.snapshot().pending.isEmpty()) delay(50)
        binding.state.snapshot().pending.single()
    }

    suspend fun answer(session: ExecutionSession, option: String) {
        val request = pending()
        session.answer(request.id, InteractionAnswer.Harness(Json.parseToJsonElement("""{"optionId":"$option"}""")))
    }

    fun toolOutputs() = events.value.filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries }.filterIsInstance<SessionEntry.ToolResult>().map { it.output }

    fun text() = events.value.filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries }.filterIsInstance<SessionEntry.AssistantMessage>().joinToString("\n") { it.text }

    fun lost() = events.value.filterIsInstance<HarnessEvent.Lost>()

    suspend fun finish(session: ExecutionSession?) {
        session?.close()
        scope.cancel()
        dir.deleteRecursively()
    }
}

private suspend fun live(rig: LiveRig = LiveRig(), block: suspend (LiveRig, ExecutionSession) -> Unit) {
    var session: ExecutionSession? = null
    try {
        session = rig.open()
        block(rig, session)
    } finally {
        rig.finish(session)
    }
}

private const val READ_PROMPT = "Use the Read tool on a.txt in the current directory and reply with its exact contents only."

val ClaudeCodeLiveTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_LIVE_CLAUDE_CODE")) {
    test("opening passes the initialize, hooks listing and settings checks") {
        live { rig, _ -> assertTrue(rig.lost().isEmpty()) }
    }

    test("a Read that policy asks about runs after an allow") {
        live { rig, session ->
            rig.send(session, READ_PROMPT, "r1")
            rig.answer(session, "allow-once")
            assertEquals(RunEndOutcome.Completed, rig.terminal().single().outcome)
            assertTrue(rig.toolOutputs().any { MARKER in it })
        }
    }

    test("a Read that policy asks about is blocked after a deny") {
        live { rig, session ->
            rig.send(session, READ_PROMPT, "r1")
            rig.answer(session, "deny")
            assertFalse(rig.terminal().single().outcome is RunEndOutcome.Failed)
            assertTrue(rig.toolOutputs().none { MARKER in it })
            assertTrue(MARKER !in rig.text())
        }
    }

    test("an allowed Bash command runs") {
        live { rig, session ->
            rig.send(session, "Run exactly this with the Bash tool and reply with its output only: printf live-bash-ok", "r1")
            assertEquals(RunEndOutcome.Completed, rig.terminal().single().outcome)
            assertEquals(1, rig.bashCalls.get())
            assertTrue(rig.toolOutputs().any { "live-bash-ok" in it })
        }
    }

    test("a stop during a running command ends the turn as cancelled") {
        live { rig, session ->
            rig.send(session, "Run exactly this with the Bash tool: sleep 60", "r1")
            withTimeout(DEADLINE_MILLIS) { while (rig.bashCalls.get() == 0) delay(50) }
            session.cancel()
            assertEquals(RunEndOutcome.Cancelled, rig.terminal().single().outcome)
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("a resumed generation keeps the CLI session id") {
        val dir = Files.createTempDirectory("claude-live-resume").toFile()
        val first = LiveRig(dir = dir)
        var id: String? = null
        try {
            live(first) { rig, session ->
                rig.send(session, "Reply with the single word ready.", "r1")
                assertEquals(RunEndOutcome.Completed, rig.terminal().single().outcome)
                id = rig.binding.state.snapshot().externalSessionId
            }
            assertNotNull(id)
            val second = LiveRig(previous = id, dir = dir)
            live(second) { rig, session ->
                rig.send(session, "Reply with the single word again.", "r2")
                assertEquals(RunEndOutcome.Completed, rig.terminal().single().outcome)
                assertEquals(id, rig.binding.state.snapshot().externalSessionId)
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
