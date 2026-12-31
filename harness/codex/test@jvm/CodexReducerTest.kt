package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessEvent
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val T = "thread-1"
private const val U = "turn-1"
private val Run = RunId("r1")

private fun started(item: CodexItem) = CodexNotification.ItemStarted(ItemNotification(T, U, item))
private fun completed(item: CodexItem) = CodexNotification.ItemCompleted(ItemNotification(T, U, item))
private fun text(delta: String, id: String = "m1") = CodexNotification.AgentMessageDelta(DeltaNotification(T, U, id, delta))
private fun message(text: String, id: String = "m1") = CodexItem("agentMessage", id, text = text)
private fun turnEnd(status: String, error: String? = null, turn: String = U) = CodexNotification.TurnCompleted(TurnNotification(T, CodexTurn(turn, status, error?.let { CodexTurnError(it) })))

private class Reduction(previous: String? = T) {
    val reducer = CodexReducer("g1").also { reducer -> previous?.let(reducer::thread) }
    val effects = mutableListOf<CodexEffect>()

    fun begin(): Reduction = apply {
        effects += reducer.reserve(Run)
        reducer.requested()
        effects += reducer.accepted(U)
    }

    fun feed(vararg notifications: CodexNotification): Reduction = apply { notifications.forEach { effects += reducer.receive(it) } }

    val events get() = effects.filterIsInstance<CodexEffect.Emit>().map { it.event }
    val outputs get() = events.filterIsInstance<HarnessEvent.Output>().map { it.event }
    val commits get() = events.filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries }
    val terminals get() = events.filterIsInstance<HarnessEvent.TurnTerminal>()
    val losses get() = events.filterIsInstance<HarnessEvent.Lost>()
}

val CodexReducerTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a message streams as deltas, is committed once at its end and the turn ends once") {
        val rig = Reduction().begin().feed(started(message("")), text("Hi "), text("there"), completed(message("Hi there")), turnEnd("completed"))
        assertEquals(listOf(AgentEvent.TextMessageContent("$T:m1", "Hi "), AgentEvent.TextMessageContent("$T:m1", "there"), AgentEvent.TextMessageEnd("$T:m1", "Hi there")), rig.outputs)
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("Hi there", "$T:m1")), rig.commits)
        assertEquals(listOf(HarnessEvent.TurnStarted(Run)), rig.events.filterIsInstance<HarnessEvent.TurnStarted>())
        assertEquals(RunEndOutcome.Completed, rig.terminals.single().outcome)
        assertTrue(!rig.reducer.busy)
    }

    test("a final text that differs from what streamed replaces it") {
        val rig = Reduction().begin().feed(started(message("")), text("Draft"), completed(message("Final")), turnEnd("completed"))
        assertTrue(AgentEvent.ExecutionEntryChanged(SessionEntry.AssistantMessage("Final", "$T:m1")) in rig.outputs)
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("Final", "$T:m1")), rig.commits)
    }

    test("a replayed completion changes nothing and a conflicting one loses the generation") {
        val replayed = Reduction().begin().feed(started(message("")), completed(message("Once")), completed(message("Once")), started(message("")), turnEnd("completed"), turnEnd("completed"))
        assertEquals(1, replayed.commits.size)
        assertEquals(1, replayed.terminals.size)
        assertTrue(replayed.losses.isEmpty())
        val conflicting = Reduction().begin().feed(completed(message("One")), completed(message("Two")))
        assertEquals(1, conflicting.losses.size)
        assertTrue(conflicting.terminals.isEmpty())
    }

    test("reasoning summaries stream as thinking and commit as one reasoning entry") {
        val reasoning = CodexItem("reasoning", "r1")
        val rig = Reduction().begin().feed(
            started(reasoning),
            CodexNotification.ReasoningDelta(DeltaNotification(T, U, "r1", "First", summaryIndex = 0), summary = true),
            CodexNotification.ReasoningDelta(DeltaNotification(T, U, "r1", "raw", contentIndex = 0), summary = false),
            CodexNotification.ReasoningDelta(DeltaNotification(T, U, "r1", "Second", summaryIndex = 1), summary = true),
            completed(reasoning.copy(summary = listOf("First", "Second"))),
            turnEnd("completed"),
        )
        assertEquals(listOf<AgentEvent>(AgentEvent.ThinkingContent("$T:r1", "First"), AgentEvent.ThinkingContent("$T:r1", "\n\nSecond")), rig.outputs)
        assertEquals(listOf<SessionEntry>(SessionEntry.Reasoning("First\n\nSecond", messageId = "$T:r1")), rig.commits)
    }

    test("a command is a tool call with its output as the result, committed in order") {
        val command = CodexItem("commandExecution", "c1", command = "ls", cwd = "/work", status = "inProgress")
        val rig = Reduction().begin().feed(
            started(command),
            CodexNotification.CommandOutputDelta(DeltaNotification(T, U, "c1", "a\n")),
            completed(command.copy(status = "completed", exitCode = 0)),
            turnEnd("completed"),
        )
        assertEquals(AgentEvent.ToolCallStart(ToolCallId("c1"), COMMAND_TOOL, """{"command":"ls","cwd":"/work"}""", nativeIdentity(COMMAND_TOOL)), rig.outputs.first())
        assertEquals(AgentEvent.ToolCallResult(ToolCallId("c1"), "a\n", false), rig.outputs[1])
        assertEquals(listOf("tool_call", "tool_result"), rig.commits.map { if (it is SessionEntry.ToolCall) "tool_call" else "tool_result" })
        assertEquals(0, rig.commits.filterIsInstance<SessionEntry.ToolResult>().single().exitCode)
    }

    test("a failed or declined command is an error result") {
        val command = CodexItem("commandExecution", "c1", command = "rm x")
        val rig = Reduction().begin().feed(started(command), completed(command.copy(status = "declined")), turnEnd("completed"))
        val result = rig.commits.filterIsInstance<SessionEntry.ToolResult>().single()
        assertTrue(result.isError)
        assertTrue(result.output.contains("did not approve"))
        val exit = Reduction().begin().feed(completed(command.copy(status = "completed", exitCode = 2, aggregatedOutput = "boom")), turnEnd("completed"))
        assertEquals("boom" to true, exit.commits.filterIsInstance<SessionEntry.ToolResult>().single().let { it.output to it.isError })
    }

    test("a file change is the apply_patch tool with its paths, kinds and diffs") {
        val change = CodexFileChange("a.txt", "+x", buildJsonObject { put("type", "add") })
        val patch = CodexItem("fileChange", "f1", status = "inProgress", changes = listOf(change))
        val rig = Reduction().begin().feed(started(patch), completed(patch.copy(status = "completed")), turnEnd("completed"))
        assertEquals(AgentEvent.ToolCallStart(ToolCallId("f1"), PATCH_TOOL, """{"changes":[{"path":"a.txt","kind":"add"}]}""", nativeIdentity(PATCH_TOOL)), rig.outputs.first())
        assertEquals(listOf("a.txt"), rig.commits.filterIsInstance<SessionEntry.ToolCall>().single().files)
        assertEquals("add a.txt\n--- a.txt\n+x", rig.commits.filterIsInstance<SessionEntry.ToolResult>().single().output)
    }

    test("a tool that is not enabled loses the generation without a terminal") {
        for (type in listOf("mcpToolCall", "dynamicToolCall", "functionCallOutput", "collabAgentToolCall")) {
            val rig = Reduction().begin().feed(started(CodexItem(type, "x1")))
            assertEquals(1, rig.losses.size, type)
            assertTrue(rig.terminals.isEmpty())
            assertTrue(CodexEffect.Kill in rig.effects)
        }
    }

    test("Codex's own item for a Kinuvo MCP call is dropped, each replay included, and any other MCP call loses the generation") {
        fun mcp(server: String, tool: String) = CodexItem("mcpToolCall", "x1", server = server, tool = tool)
        val rig = Reduction().begin().apply { reducer.mcp(setOf("probe")) }.feed(started(mcp("kinuvo", "probe")), started(mcp("kinuvo", "probe")), completed(mcp("kinuvo", "probe")), turnEnd("completed"))
        assertTrue(rig.outputs.isEmpty() && rig.commits.isEmpty() && rig.losses.isEmpty())
        assertEquals(RunEndOutcome.Completed, rig.terminals.single().outcome)
        for ((server, tool) in listOf("other" to "probe", "kinuvo" to "other")) {
            assertEquals(1, Reduction().begin().apply { reducer.mcp(setOf("probe")) }.feed(started(mcp(server, tool))).losses.size, "$server/$tool")
        }
    }

    test("a workspace server's MCP call is recorded as a native tool call with its result, and the turn warns once naming the servers") {
        fun mcp(status: String, server: String = "ws", tool: String = "t") = CodexItem("mcpToolCall", "x1", server = server, tool = tool, status = status, arguments = buildJsonObject { put("q", 1) })
        val rig = Reduction().begin().apply { effects += reducer.mcp(setOf("probe"), mapOf("ws" to setOf("t"), "other" to emptySet())) }
        rig.apply { effects += reducer.mcp(setOf("probe"), mapOf("ws" to setOf("t"), "other" to emptySet())) }
        val done = mcp("completed").copy(result = Json.parseToJsonElement("""{"content":[{"type":"text","text":"a"},{"type":"text","text":"b"}]}"""))
        rig.feed(started(mcp("inProgress")), completed(done), turnEnd("completed"))
        assertEquals(AgentEvent.ToolCallStart(ToolCallId("x1"), "mcp__ws__t", """{"q":1}"""), rig.outputs.first())
        assertEquals(SessionEntry.ToolResult(ToolCallId("x1"), "mcp__ws__t", "a\nb", false), rig.commits.filterIsInstance<SessionEntry.ToolResult>().single())
        val notice = rig.commits.filterIsInstance<SessionEntry.Notice>().single()
        assertEquals("harness_workspace_mcp", notice.code)
        assertTrue("other, ws" in notice.message, notice.message)
        assertTrue(rig.losses.isEmpty())
        assertEquals(RunEndOutcome.Completed, rig.terminals.single().outcome)
    }

    test("a workspace MCP call that errors is a failed result, and one from an unlisted server or tool loses the generation") {
        val failed = CodexItem("mcpToolCall", "x1", server = "ws", tool = "t", status = "failed", error = Json.parseToJsonElement("""{"message":"boom"}"""))
        val rig = Reduction().begin().apply { reducer.mcp(emptySet(), mapOf("ws" to setOf("t"))) }.feed(completed(failed), turnEnd("completed"))
        assertEquals("boom" to true, rig.commits.filterIsInstance<SessionEntry.ToolResult>().single().let { it.output to it.isError })
        for ((server, tool) in listOf("other" to "t", "ws" to "x", "kinuvo" to "t")) {
            val lost = Reduction().begin().apply { reducer.mcp(emptySet(), mapOf("ws" to setOf("t"))) }.feed(started(CodexItem("mcpToolCall", "x1", server = server, tool = tool)))
            assertEquals(1, lost.losses.size, "$server/$tool")
        }
    }

    test("items that run nothing are ignored, and a compaction is a notice") {
        val rig = Reduction().begin().feed(started(CodexItem("userMessage", "u1")), completed(CodexItem("plan", "p1")), started(CodexItem("contextCompaction", "k1")), completed(CodexItem("contextCompaction", "k1")), turnEnd("completed"))
        assertTrue(rig.losses.isEmpty())
        assertEquals(listOf("harness_compacted"), rig.commits.filterIsInstance<SessionEntry.Notice>().map { it.code })
    }

    test("output for another thread or turn loses the generation") {
        assertEquals(1, Reduction().begin().feed(CodexNotification.ItemStarted(ItemNotification("other", U, message("")))).losses.size)
        assertEquals(1, Reduction().begin().feed(CodexNotification.ItemStarted(ItemNotification(T, "turn-2", message("")))).losses.size)
        assertEquals(1, Reduction().begin().feed(turnEnd("completed", turn = "turn-2")).losses.size)
        assertEquals(1, Reduction().begin().feed(text("x")).losses.size)
    }

    test("a failed turn carries its redacted error, usage is summed, and an unknown status loses") {
        val usage = { input: Long, output: Long -> CodexNotification.TokenUsageUpdated(TokenUsageNotification(T, U, TokenUsage(TokenBreakdown(inputTokens = input, outputTokens = output), TokenBreakdown()))) }
        val failed = Reduction().begin().feed(usage(10, 4), usage(5, 1), turnEnd("failed", "Quota for sk-abcdefgh12345678"))
        val outcome = assertIs<RunEndOutcome.Failed>(failed.terminals.single().outcome)
        assertTrue("sk-abcdefgh12345678" !in outcome.message && "Quota" in outcome.message)
        assertEquals(RunUsage(15, 5), failed.terminals.single().usage)
        val stale = CodexNotification.TokenUsageUpdated(TokenUsageNotification(T, "previous-turn", TokenUsage(TokenBreakdown(inputTokens = 99, outputTokens = 99), TokenBreakdown())))
        val resumed = Reduction().begin().feed(stale, usage(1, 1), turnEnd("completed"))
        assertTrue(resumed.losses.isEmpty())
        assertEquals(RunUsage(1, 1), resumed.terminals.single().usage)
        assertEquals(1, Reduction().begin().feed(turnEnd("inProgress")).losses.size)
        val retried = Reduction().begin().feed(CodexNotification.Error(ErrorNotification(T, U, CodexTurnError("transient"), willRetry = true)), turnEnd("failed"))
        assertTrue("transient" !in (retried.terminals.single().outcome as RunEndOutcome.Failed).message)
    }

    test("unfinished text is committed at the end of the turn") {
        val rig = Reduction().begin().feed(started(message("")), text("Partial"), turnEnd("completed"))
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("Partial", "$T:m1")), rig.commits)
    }

    test("a stop interrupts once the turn is known and the turn ends cancelled with a notice") {
        val rig = Reduction()
        rig.effects += rig.reducer.reserve(Run)
        rig.reducer.requested()
        assertEquals(emptyList(), rig.reducer.stop())
        assertEquals(Run, rig.reducer.stopping)
        assertEquals(listOf<CodexEffect>(CodexEffect.Interrupt(U)), rig.reducer.accepted(U))
        assertEquals(emptyList(), rig.reducer.stop())
        rig.feed(started(message("")), text("Cut"), turnEnd("interrupted"))
        assertEquals(RunEndOutcome.Cancelled, rig.terminals.single().outcome)
        val notice = rig.commits.filterIsInstance<SessionEntry.Notice>().single()
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("Cut", "$T:m1")), notice.draft)
        assertEquals(null, rig.reducer.stopping)
    }

    test("a stop on a turn that is already known interrupts at once, and an interrupt nobody asked for is a failure") {
        val rig = Reduction().begin()
        assertEquals(listOf<CodexEffect>(CodexEffect.Interrupt(U)), rig.reducer.stop())
        assertIs<RunEndOutcome.Failed>(Reduction().begin().feed(turnEnd("interrupted")).terminals.single().outcome)
    }

    test("a run that never requested its turn is abandoned as cancelled, and one Codex refused too") {
        val rig = Reduction()
        rig.effects += rig.reducer.reserve(Run)
        rig.effects += rig.reducer.abandoned()
        assertEquals(RunEndOutcome.Cancelled, rig.terminals.single().outcome)
        assertTrue(!rig.reducer.busy)
        val requested = Reduction()
        requested.effects += requested.reducer.reserve(Run)
        requested.reducer.requested()
        assertEquals(emptyList(), requested.reducer.abandoned())
        assertEquals(RunEndOutcome.Cancelled, (requested.reducer.abandoned(refused = true).filterIsInstance<CodexEffect.Emit>().single().event as HarnessEvent.TurnTerminal).outcome)
    }

    test("an expired stop loses the generation once, and nothing follows a loss") {
        val rig = Reduction().begin()
        rig.reducer.stop()
        assertEquals(emptyList(), rig.reducer.stopExpired(RunId("other")))
        rig.effects += rig.reducer.stopExpired(Run)
        assertEquals(1, rig.losses.size)
        assertEquals(emptyList(), rig.reducer.lost("again"))
        assertEquals(emptyList(), rig.reducer.receive(turnEnd("completed")))
        assertTrue(rig.reducer.isLost)
        assertTrue(rig.terminals.isEmpty())
    }

    test("a stop deadline does nothing until the turn is requested, so preparing may outlast it and the run is abandoned as cancelled") {
        val rig = Reduction()
        rig.effects += rig.reducer.reserve(Run)
        rig.reducer.stop()
        assertEquals(emptyList(), rig.reducer.stopExpired(Run))
        assertTrue(!rig.reducer.isLost)
        rig.effects += rig.reducer.abandoned()
        assertEquals(RunEndOutcome.Cancelled, rig.terminals.single().outcome)
        assertTrue(rig.losses.isEmpty())
    }

    test("a refused call is a notice ordered inside its turn, and dropped once the turn ended or the generation is lost") {
        val rig = Reduction().begin()
        rig.effects += rig.reducer.denied(Run, "c1", "Not approved")
        rig.effects += rig.reducer.denied(Run, "c1", "Not approved")
        assertEquals(listOf("harness_call_denied"), rig.commits.filterIsInstance<SessionEntry.Notice>().map { it.code })
        rig.feed(turnEnd("completed"))
        val before = rig.effects.size
        rig.effects += rig.reducer.denied(Run, "c2", "Not approved")
        assertEquals(before, rig.effects.size)
        val other = Reduction().begin()
        assertEquals(emptyList(), other.reducer.denied(RunId("r2"), "c1", "Not approved"))
        assertEquals("Refused a tool call: Not approved", (Reduction().begin().also { it.effects += it.reducer.denied(Run, "c1", "Not approved") }.commits.filterIsInstance<SessionEntry.Notice>().single()).message)
        val lost = Reduction().begin()
        lost.reducer.lost("gone")
        assertEquals(emptyList(), lost.reducer.denied(Run, "c1", "Not approved"))
    }

    test("hosted web search is expected only in a turn started with it enabled") {
        val item = CodexItem("webSearch", "w1")
        val off = Reduction().begin().feed(started(item))
        assertEquals(1, off.losses.size)
        val on = Reduction()
        on.effects += on.reducer.reserve(Run)
        on.reducer.webSearch(true)
        on.reducer.requested()
        on.effects += on.reducer.accepted(U)
        on.feed(started(item), completed(item), turnEnd("completed"))
        assertTrue(on.losses.isEmpty())
        assertEquals(RunEndOutcome.Completed, on.terminals.single().outcome)
    }

    test("a plan item is Codex's own output and runs nothing") {
        val rig = Reduction().begin().feed(started(CodexItem("plan", "p1", text = "1. Look")), completed(CodexItem("plan", "p1", text = "1. Look")), turnEnd("completed"))
        assertTrue(rig.losses.isEmpty())
        assertTrue(rig.commits.isEmpty())
        assertEquals(RunEndOutcome.Completed, rig.terminals.single().outcome)
    }

    test("a reservation is refused while a turn runs or the generation is lost") {
        val rig = Reduction().begin()
        assertTrue(runCatching { rig.reducer.reserve(RunId("r2")) }.isFailure)
        rig.reducer.close()
        assertTrue(runCatching { rig.reducer.reserve(RunId("r3")) }.isFailure)
    }
}
