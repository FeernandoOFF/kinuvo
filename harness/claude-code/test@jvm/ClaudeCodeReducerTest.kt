package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessEvent
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private val run = RunId("run-1")

private fun out(line: String) = (decodeFrame(line) as IncomingFrame.Output).message

private fun stream(event: String, sid: String = "s1") = """{"type":"stream_event","session_id":"$sid","uuid":"e${event.hashCode()}","parent_tool_use_id":null,"event":$event}"""

private fun start(id: String) = stream("""{"type":"message_start","message":{"id":"$id"}}""")
private fun blockStart(index: Int, block: String) = stream("""{"type":"content_block_start","index":$index,"content_block":$block}""")
private fun text(index: Int, value: String) = stream("""{"type":"content_block_delta","index":$index,"delta":{"type":"text_delta","text":"$value"}}""")
private fun stop(index: Int) = stream("""{"type":"content_block_stop","index":$index}""")

private fun full(id: String, blocks: String, uuid: String = "a-$id", sid: String = "s1", parent: String? = null) =
    """{"type":"assistant","uuid":"$uuid","session_id":"$sid","parent_tool_use_id":${parent?.let { "\"$it\"" }},"message":{"id":"$id","role":"assistant","content":[$blocks]}}"""

private fun result(subtype: String = "success", isError: Boolean = false, text: String? = null, uuid: String = "r1") =
    """{"type":"result","subtype":"$subtype","is_error":$isError,${text?.let { "\"result\":\"$it\"," }.orEmpty()}"uuid":"$uuid","session_id":"s1","usage":{"input_tokens":3,"output_tokens":4,"cache_creation_input_tokens":5,"cache_read_input_tokens":6}}"""

private fun toolResult(id: String, content: String = "\"ok\"", isError: Boolean = false) =
    """{"type":"user","uuid":"u$id","session_id":"s1","parent_tool_use_id":null,"message":{"role":"user","content":[{"type":"tool_result","tool_use_id":"$id","content":$content,"is_error":$isError}]}}"""

private class TurnRig(previous: String? = null) {
    val reducer = ClaudeCodeReducer(previous, "gen")
    val effects = mutableListOf<ClaudeCodeEffect>()
    init { effects += reducer.reserve(run); effects += reducer.written() }
    fun feed(vararg lines: String) { lines.forEach { effects += reducer.receive(out(it)) } }
    val events get() = effects.filterIsInstance<ClaudeCodeEffect.Emit>().map { it.event }
    val outputs get() = events.filterIsInstance<HarnessEvent.Output>().map { it.event }
    val commits get() = events.filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries }
    val terminals get() = events.filterIsInstance<HarnessEvent.TurnTerminal>()
    val losts get() = events.filterIsInstance<HarnessEvent.Lost>()
    val accepted get() = effects.count { it is ClaudeCodeEffect.Accepted }
}

private const val TEXT_BLOCK = """{"type":"text","text":"Hi there"}"""
private const val TOOL_BLOCK = """{"type":"tool_use","id":"tu1","name":"Bash","input":{"command":"ls"}}"""

val ClaudeCodeReducerTest by testSuite {
    test("a run starts before its output, and a streamed turn commits once with the result's usage") {
        val rig = TurnRig()
        rig.feed(
            start("m1"), blockStart(0, """{"type":"text","text":""}"""), text(0, "Hi"), text(0, " there"), stop(0),
            full("m1", TEXT_BLOCK), result(text = "Hi there"),
        )
        assertEquals(HarnessEvent.TurnStarted(run), rig.events.first())
        assertEquals(listOf(AgentEvent.TextMessageContent("s1:m1:0", "Hi"), AgentEvent.TextMessageContent("s1:m1:0", " there"), AgentEvent.TextMessageEnd("s1:m1:0", "Hi there")), rig.outputs)
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("Hi there", "s1:m1:0")), rig.commits)
        assertEquals(listOf(HarnessEvent.TurnTerminal(run, RunEndOutcome.Completed, RunUsage(14, 4))), rig.terminals)
        assertTrue(rig.events.last() is HarnessEvent.TurnTerminal || rig.effects.last() is ClaudeCodeEffect.Phase)
        assertEquals(1, rig.accepted)
    }

    test("system init is not evidence that the turn was consumed, and it captures the session id once") {
        val rig = TurnRig()
        rig.feed(SYSTEM_INIT.replace("\"s1\"", "\"new\""))
        assertEquals(0, rig.accepted)
        assertEquals(listOf(ClaudeCodeEffect.Reference("new")), rig.effects.filterIsInstance<ClaudeCodeEffect.Reference>())
        rig.feed(start("m1").replace("\"s1\"", "\"new\""))
        assertEquals(1, rig.effects.count { it is ClaudeCodeEffect.Reference })
        assertEquals(1, rig.accepted)
    }

    test("a different session id than the resumed one loses the generation") {
        val rig = TurnRig(previous = "old")
        rig.feed(SYSTEM_INIT)
        assertEquals(1, rig.losts.size)
        assertTrue(rig.terminals.isEmpty())
        assertTrue(ClaudeCodeEffect.Kill in rig.effects)
    }

    test("interleaved thinking, text and a tool call commit in block order from the full message") {
        val rig = TurnRig()
        rig.feed(
            start("m1"), blockStart(0, """{"type":"thinking","thinking":""}"""),
            stream("""{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hmm"}}"""), stop(0),
            blockStart(1, """{"type":"text","text":"Look"}"""), stop(1),
            blockStart(2, """{"type":"tool_use","id":"tu1","name":"Bash","input":{}}"""),
            stream("""{"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"command\":\"ls\"}"}}"""), stop(2),
            full("m1", """{"type":"thinking","thinking":"hmm"},{"type":"text","text":"Look"},$TOOL_BLOCK"""),
        )
        assertEquals(1, rig.outputs.count { it is AgentEvent.ToolCallStart })
        assertEquals(AgentEvent.ToolCallStart(ToolCallId("tu1"), "Bash", """{"command":"ls"}""", nativeIdentity("Bash")), rig.outputs.single { it is AgentEvent.ToolCallStart })
        assertEquals(
            listOf<SessionEntry>(
                SessionEntry.Reasoning("hmm", messageId = "s1:m1:0"),
                SessionEntry.AssistantMessage("Look", "s1:m1:1"),
                SessionEntry.ToolCall(ToolCallId("tu1"), "Bash", """{"command":"ls"}""", nativeIdentity("Bash")),
            ),
            rig.commits,
        )
    }

    test("thinking the full message leaves out keeps what was streamed, before the text") {
        val rig = TurnRig()
        rig.feed(
            start("m1"), blockStart(0, """{"type":"thinking","thinking":""}"""),
            stream("""{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"hmm"}}"""), stop(0),
            blockStart(1, """{"type":"text","text":"Look"}"""), stop(1),
            full("m1", """{"type":"thinking","thinking":""},{"type":"text","text":"Look"}"""),
        )
        assertEquals(listOf<SessionEntry>(SessionEntry.Reasoning("hmm", messageId = "s1:m1:0"), SessionEntry.AssistantMessage("Look", "s1:m1:1")), rig.commits)
    }

    test("empty thinking shows nothing") {
        val rig = TurnRig()
        rig.feed(
            start("m1"), blockStart(0, """{"type":"thinking","thinking":""}"""),
            stream("""{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":""}}"""), stop(0),
            full("m1", """{"type":"thinking","thinking":""}"""),
        )
        assertTrue(rig.outputs.none { it is AgentEvent.ThinkingContent })
        assertTrue(rig.commits.isEmpty())
    }

    test("one block per full frame and a repeated frame are committed once") {
        val rig = TurnRig()
        rig.feed(full("m1", """{"type":"text","text":"A"}""", uuid = "f1"), full("m1", """{"type":"text","text":"A"}""", uuid = "f1"), full("m1", TOOL_BLOCK, uuid = "f2"))
        assertEquals(listOf("s1:m1:0", "tu1"), rig.commits.map { (it as? SessionEntry.AssistantMessage)?.messageId ?: (it as SessionEntry.ToolCall).id.value })
    }

    test("a full message that extends the streamed text sends the missing suffix, and one that differs replaces it") {
        val rig = TurnRig()
        rig.feed(start("m1"), blockStart(0, """{"type":"text","text":"Hel"}"""), full("m1", """{"type":"text","text":"Hello"}"""))
        assertEquals(listOf("Hel", "lo"), rig.outputs.filterIsInstance<AgentEvent.TextMessageContent>().map { it.delta })
        val other = TurnRig()
        other.feed(start("m1"), blockStart(0, """{"type":"text","text":"Hel"}"""), stop(0), full("m1", """{"type":"text","text":"Howdy"}"""))
        assertEquals(AgentEvent.ExecutionEntryChanged(SessionEntry.AssistantMessage("Howdy", "s1:m1:0")), other.outputs.filterIsInstance<AgentEvent.ExecutionEntryChanged>().single())
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("Howdy", "s1:m1:0")), other.commits)
    }

    test("a tool result carries the call's name, is_error belongs to the result and not the run") {
        val rig = TurnRig()
        rig.feed(full("m1", TOOL_BLOCK), toolResult("tu1", """[{"type":"text","text":"a"},{"type":"image"}]""", isError = true), result(text = "done"))
        assertEquals(AgentEvent.ToolCallResult(ToolCallId("tu1"), "a\n[unsupported image content]", true, nativeIdentity("Bash")), rig.outputs.filterIsInstance<AgentEvent.ToolCallResult>().single())
        assertEquals(SessionEntry.ToolResult(ToolCallId("tu1"), "Bash", "a\n[unsupported image content]", true, identity = nativeIdentity("Bash")), rig.commits.filterIsInstance<SessionEntry.ToolResult>().single())
        assertEquals(RunEndOutcome.Completed, rig.terminals.single().outcome)
    }

    test("a streamed-only tool call is committed before its result") {
        val rig = TurnRig()
        rig.feed(start("m1"), blockStart(0, """{"type":"tool_use","id":"tu1","name":"Bash","input":{}}"""), stop(0), toolResult("tu1"))
        assertEquals(listOf("tool_call", "tool_result"), rig.commits.map { if (it is SessionEntry.ToolCall) "tool_call" else "tool_result" })
    }

    test("a tool result without a call, a changed call and a conflicting result lose the generation") {
        TurnRig().also { it.feed(toolResult("nope")) }.let { assertEquals(1, it.losts.size) }
        TurnRig().also { it.feed(full("m1", TOOL_BLOCK, uuid = "f1"), full("m2", TOOL_BLOCK.replace("ls", "pwd"), uuid = "f2")) }.let { assertEquals(1, it.losts.size) }
        TurnRig().also { it.feed(full("m1", TOOL_BLOCK), toolResult("tu1", "\"a\""), toolResult("tu1", "\"b\"")) }.let { assertEquals(1, it.losts.size) }
    }

    test("a default the CLI adds to only one of a call's frames is the same call") {
        val rig = TurnRig()
        rig.feed(start("m1"), blockStart(0, """{"type":"tool_use","id":"tu1","name":"Edit","input":{}}"""),
            stream("""{"type":"content_block_delta","index":0,"delta":{"type":"input_json_delta","partial_json":"{\"file_path\":\"a\",\"old_string\":\"x\",\"new_string\":\"y\"}"}}"""),
            full("m1", """{"type":"tool_use","id":"tu1","name":"Edit","input":{"replace_all":false,"file_path":"a","old_string":"x","new_string":"y"}}"""), stop(0),
            toolResult("tu1"), result(text = "done"))
        assertTrue(rig.losts.isEmpty())
        assertEquals(1, rig.commits.filterIsInstance<SessionEntry.ToolCall>().size)
        assertEquals(RunEndOutcome.Completed, rig.terminals.single().outcome)
    }

    test("result without assistant text commits it once under a stable id, and never twice") {
        val only = TurnRig()
        only.feed(result(text = "answer"))
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("answer", "s1:result:r1")), only.commits)
        val streamed = TurnRig()
        streamed.feed(full("m1", TEXT_BLOCK), result(text = "Hi there"))
        assertEquals(1, streamed.commits.size)
    }

    test("stream-only blocks are committed at the result") {
        val rig = TurnRig()
        rig.feed(start("m1"), blockStart(0, """{"type":"text","text":"x"}"""), stop(0), result())
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("x", "s1:m1:0")), rig.commits)
    }

    test("only a success result that is not an error completes; every other result fails with a bounded summary") {
        fun outcome(line: String) = TurnRig().also { it.feed(line) }.terminals.single().outcome
        assertEquals(RunEndOutcome.Completed, outcome(result()))
        for (subtype in listOf("error_during_execution", "error_max_turns", "error_max_budget_usd", "error_max_structured_output_retries", "future_subtype")) {
            assertEquals(RunEndOutcome.Failed("Claude Code ended the turn ($subtype)"), outcome(result(subtype, isError = true)))
        }
        assertIs<RunEndOutcome.Failed>(outcome(result(isError = true, text = "x".repeat(2000))).also { assertTrue((it as RunEndOutcome.Failed).message.length <= 500) })
    }

    test("a stop ends the run as cancelled with the partial text in an interrupted notice, and interrupts once") {
        val rig = TurnRig()
        rig.feed(start("m1"), blockStart(0, """{"type":"text","text":"Part"}"""))
        assertEquals(listOf(ClaudeCodeEffect.Interrupt), rig.reducer.stop())
        assertEquals(emptyList(), rig.reducer.stop())
        rig.feed(result("error_during_execution", isError = true))
        assertEquals(RunEndOutcome.Cancelled, rig.terminals.single().outcome)
        val notice = rig.commits.single() as SessionEntry.Notice
        assertEquals("interrupted", notice.code)
        assertEquals(listOf<SessionEntry>(SessionEntry.AssistantMessage("Part", "s1:m1:0")), notice.draft)
    }

    test("the real result of an interrupted turn ends a stopping run as cancelled, and any other run as failed") {
        val interrupted = REAL_INTERRUPT_RESULT.replace("7479e27e-be37-459d-aaf6-9d0978dedf9e", "s1")
        val stopping = TurnRig()
        stopping.feed(start("m1"), blockStart(0, """{"type":"text","text":"Part"}"""))
        stopping.reducer.stop()
        stopping.feed(interrupted)
        assertEquals(RunEndOutcome.Cancelled, stopping.terminals.single().outcome)
        assertEquals(1, stopping.effects.count { it == ClaudeCodeEffect.Phase(ExecutionPhase.Idle) })
        val unprompted = TurnRig()
        unprompted.feed(interrupted)
        assertIs<RunEndOutcome.Failed>(unprompted.terminals.single().outcome)
    }

    test("a stop before the input is written interrupts only once it is written, and an abandoned run is cancelled alone") {
        val reducer = ClaudeCodeReducer(null, "gen")
        reducer.reserve(run)
        assertEquals(emptyList(), reducer.stop())
        assertEquals(listOf(ClaudeCodeEffect.Interrupt), reducer.written())
        val abandoned = ClaudeCodeReducer(null, "gen")
        abandoned.reserve(run)
        val effects = abandoned.abandoned()
        assertEquals(HarnessEvent.TurnTerminal(run, RunEndOutcome.Cancelled), (effects.first() as ClaudeCodeEffect.Emit).event)
        assertEquals(emptyList(), abandoned.abandoned())
        assertTrue(!abandoned.busy)
    }

    test("an expired stop loses the generation, but not a later run's") {
        val rig = TurnRig()
        rig.reducer.stop()
        rig.feed(result())
        assertEquals(emptyList(), rig.reducer.stopExpired(run))
        val again = TurnRig()
        again.reducer.stop()
        assertEquals(1, again.reducer.stopExpired(run).count { it is ClaudeCodeEffect.Emit })
    }

    test("loss is reported once and nothing follows it") {
        val rig = TurnRig()
        rig.feed(full("m1", TEXT_BLOCK))
        val before = rig.effects.size
        rig.effects += rig.reducer.lost("gone")
        rig.effects += rig.reducer.lost("again")
        rig.feed(result())
        assertEquals(1, rig.losts.size)
        assertEquals(before + 2, rig.effects.size)
        assertTrue(rig.terminals.isEmpty())
    }

    test("a duplicate result is ignored, output outside a turn loses the generation, and trailing status is harmless") {
        val rig = TurnRig()
        rig.feed(result(), result(), """{"type":"system","subtype":"status","session_id":"s1"}""")
        assertEquals(1, rig.terminals.size)
        assertTrue(rig.losts.isEmpty())
        rig.feed(full("m9", TEXT_BLOCK))
        assertEquals(1, rig.losts.size)
    }

    test("sub-agent output and unknown content are refused or noted, not mixed in") {
        TurnRig().also { it.feed(full("m1", TEXT_BLOCK, parent = "tu9")) }.let { assertEquals(1, it.losts.size) }
        val rig = TurnRig()
        rig.feed(full("m1", """{"type":"server_tool_use","id":"x"},{"type":"redacted_thinking","data":"x"}"""))
        assertEquals(listOf("unsupported_content"), rig.commits.map { (it as SessionEntry.Notice).code })
    }

    test("a compact boundary is noted once") {
        val rig = TurnRig()
        val line = """{"type":"system","subtype":"compact_boundary","uuid":"c1","session_id":"s1"}"""
        rig.feed(line, line)
        assertEquals(1, rig.commits.size)
    }

    test("a non-default permission mode loses the generation") {
        TurnRig().also { it.feed(SYSTEM_INIT.replace("\"permissionMode\":\"default\"", "\"permissionMode\":\"acceptEdits\"")) }.let { assertEquals(1, it.losts.size) }
    }

    test("a call verified as delegated to the Kinuvo MCP server leaves no CLI transcript, streamed or full") {
        val rig = TurnRig()
        rig.feed(start("m1"), blockStart(0, """{"type":"tool_use","id":"tk1","name":"mcp__kinuvo__echo","input":{}}"""), stop(0))
        assertTrue(rig.outputs.none { it is AgentEvent.ToolCallStart })
        rig.effects += rig.reducer.delegated("tk1")
        rig.feed(full("m1", """{"type":"tool_use","id":"tk1","name":"mcp__kinuvo__echo","input":{}}"""), toolResult("tk1"), result(text = "done"))
        assertTrue(rig.outputs.none { it is AgentEvent.ToolCallStart || it is AgentEvent.ToolCallResult })
        assertTrue(rig.commits.none { it is SessionEntry.ToolCall || it is SessionEntry.ToolResult })
        assertEquals(1, rig.terminals.size)
    }

    test("ownership that arrives before the call's blocks still suppresses it") {
        val rig = TurnRig()
        rig.effects += rig.reducer.delegated("tk1")
        rig.feed(full("m1", """{"type":"tool_use","id":"tk1","name":"mcp__kinuvo__echo","input":{}}"""), toolResult("tk1"), result())
        assertTrue(rig.outputs.none { it is AgentEvent.ToolCallStart || it is AgentEvent.ToolCallResult })
        assertTrue(rig.commits.none { it is SessionEntry.ToolCall || it is SessionEntry.ToolResult })
    }

    test("a Kinuvo-prefixed call the hook never took is held, then shown with its result") {
        val rig = TurnRig()
        rig.feed(full("m1", """{"type":"tool_use","id":"tk1","name":"mcp__kinuvo__echo","input":{}}"""))
        assertTrue(rig.outputs.none { it is AgentEvent.ToolCallStart })
        rig.feed(toolResult("tk1", isError = true), result())
        assertEquals(1, rig.outputs.count { it is AgentEvent.ToolCallStart })
        assertEquals(listOf(SessionEntry.ToolCall::class, SessionEntry.ToolResult::class), rig.commits.filter { it is SessionEntry.ToolCall || it is SessionEntry.ToolResult }.map { it::class })
    }

    test("a held call with no result is shown when the turn ends") {
        val rig = TurnRig()
        rig.feed(full("m1", """{"type":"tool_use","id":"tk1","name":"mcp__kinuvo__echo","input":{}}"""), result(subtype = "error_during_execution", isError = true))
        assertEquals(1, rig.commits.count { it is SessionEntry.ToolCall })
    }

    test("native and unowned mcp calls next to a delegated one keep their transcript, and other text is kept") {
        val rig = TurnRig()
        rig.effects += rig.reducer.delegated("tk1")
        rig.feed(full("m1", """{"type":"text","text":"before"},{"type":"tool_use","id":"tk1","name":"mcp__kinuvo__echo","input":{}},{"type":"tool_use","id":"tb1","name":"Bash","input":{"command":"ls"}},{"type":"tool_use","id":"tx1","name":"mcp__other__x","input":{}}"""))
        rig.feed(toolResult("tk1"), toolResult("tb1"), toolResult("tx1"), result())
        val calls = rig.commits.filterIsInstance<SessionEntry.ToolCall>().map { it.name }
        assertEquals(listOf("Bash", "mcp__other__x"), calls)
        assertTrue(rig.commits.any { it is SessionEntry.AssistantMessage })
        assertEquals(2, rig.commits.count { it is SessionEntry.ToolResult })
    }

    test("ownership claimed for an unknown id or after the turn is ignored") {
        val rig = TurnRig()
        rig.feed(full("m1", TEXT_BLOCK), result(text = "Hi there"))
        assertTrue(rig.reducer.delegated("late").isEmpty())
        rig.effects += rig.reducer.reserve(RunId("run-2"))
        rig.feed(full("m2", """{"type":"tool_use","id":"late","name":"mcp__kinuvo__echo","input":{}}"""), toolResult("late"), result(uuid = "r2"))
        assertEquals(1, rig.commits.count { it is SessionEntry.ToolCall })
    }
}
