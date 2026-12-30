package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.Test
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessSink
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.HarnessVerdict
import kinuvo.harness.RunKind
import kinuvo.harness.SessionBinding
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class StubPolicy : HarnessPolicy {
    val calls = mutableListOf<HarnessToolCall>()
    var verdict: suspend (HarnessToolCall) -> HarnessVerdict = { HarnessVerdict.Ask }
    override suspend fun decide(registration: AgentRegistration, session: SessionId, kind: RunKind, call: HarnessToolCall): HarnessVerdict {
        calls += call
        return verdict(call)
    }
}

private fun parse(text: String) = Json.parseToJsonElement(text)

private class RequestsRig(scope: TestScope) {
    val policy = StubPolicy()
    val notices = mutableListOf<Triple<RunId, String, String>>()
    val binding = SessionBinding.of(
        SessionId("s"),
        object : ExecutionSink {
            override suspend fun publish(event: AgentEvent) {}
            override suspend fun commit(entries: List<SessionEntry>) {}
        },
        HarnessSink { }, { _, _ -> }, scope.backgroundScope,
    )
    val requests = CodexRequests(AgentRegistration(AgentId("a"), "Agent", "c", cwd = "/work"), binding, policy).also { it.notify = { run, id, reason -> notices += Triple(run, id, reason) } }
    val run = CodexRun(RunId("r1"), RunKind.Chat()).also { it.bindThread("th1"); it.bindTurn("tu1") }

    suspend fun begin(run: CodexRun = this.run) = requests.begin(run)
    suspend fun pending() = binding.state.snapshot().pending

    suspend fun answer(option: String?) {
        val value: JsonElement = option?.let { parse("""{"optionId":"$it"}""") } ?: JsonNull
        assertTrue(requests.answer(pending().single().id, InteractionAnswer.Harness(value)))
    }
}

private fun hook(id: String, name: String, input: String, thread: String = "th1", turn: String = "tu1", extra: String = "") =
    """{"hook_event_name":"PreToolUse","session_id":"$thread","turn_id":"$turn","transcript_path":"/x","cwd":"/work","model":"m","permission_mode":"default","tool_name":"$name","tool_input":$input,"tool_use_id":"$id"$extra}"""

private fun bash(command: String) = """{"command":${JsonPrimitive(command)}}"""
private fun patchInput(vararg paths: String) = """{"command":${JsonPrimitive("*** Begin Patch\n" + paths.joinToString("") { "*** Add File: $it\n+x\n" } + "*** End Patch")}}"""

private val CodexHookResult.output get() = parse(body).jsonObject["hookSpecificOutput"]!!.jsonObject

private suspend fun Test.ExecutionScope.virtual(block: suspend TestScope.() -> Unit) = with(testScope) { block() }

val CodexRequestsTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("an allowed call returns its exact original input; Ask and Deny follow the policy, one typed call per hook") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        val inputs = mapOf("Bash" to bash("echo  hi 'a b'"), "apply_patch" to patchInput("a.txt", "b/c.txt"))
        var n = 0
        for ((name, input) in inputs) {
            rig.policy.verdict = { HarnessVerdict.Allow }
            val allowed = rig.requests.hook(hook("t${n++}", name, input))
            assertTrue(allowed.allowed)
            assertEquals("allow", allowed.output["permissionDecision"]!!.jsonPrimitive.content)
            assertEquals(parse(input), allowed.output["updatedInput"])
            rig.policy.verdict = { HarnessVerdict.Deny("no") }
            val denied = rig.requests.hook(hook("t${n++}", name, input))
            assertFalse(denied.allowed)
            assertEquals("no", denied.body)
        }
        assertEquals(listOf("tool:codex/default/Bash", "tool:codex/default/Bash", "tool:codex/default/apply_patch", "tool:codex/default/apply_patch"), rig.policy.calls.map { it.native!!.identity.key })
        assertEquals("echo  hi 'a b'", rig.policy.calls.first().command)
        assertEquals(HarnessToolCategory.Edit, rig.policy.calls.last().native!!.category)
        assertEquals(listOf("a.txt", "b/c.txt"), rig.policy.calls.last().native!!.paths)
        assertEquals(listOf("t1", "t3"), rig.notices.map { it.second })
    } }

    test("a patch is decided as one call covering every path, and a malformed patch never reaches the policy") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.policy.verdict = { HarnessVerdict.Deny("path denied") }
        assertFalse(rig.requests.hook(hook("t1", "apply_patch", patchInput("ok.txt", "secret.txt"))).allowed)
        assertEquals(1, rig.policy.calls.size)
        val refused = rig.requests.hook(hook("t2", "apply_patch", """{"command":"*** Begin Patch\n*** Add File: a\n"}"""))
        assertFalse(refused.allowed)
        assertEquals(1, rig.policy.calls.size)
        assertEquals(2, rig.notices.size)
    } }

    test("a policy denial shows a bounded, sanitized reason and one notice") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.policy.verdict = { HarnessVerdict.Deny("blocked\u0000 by " + "x".repeat(500)) }
        val reply = rig.requests.hook(hook("t1", "Bash", bash("ls")))
        assertTrue(reply.body.length <= 200 && "\u0000" !in reply.body && reply.body.isNotBlank())
        assertEquals(1, rig.notices.size)
        assertEquals("t1", rig.notices.single().second)
    } }

    test("a policy failure, an unknown or disabled tool and an MCP tool are denied") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.policy.verdict = { error("boom") }
        assertFalse(rig.requests.hook(hook("t1", "Bash", bash("ls"))).allowed)
        rig.policy.verdict = { HarnessVerdict.Allow }
        for ((i, name) in listOf("update_plan", "view_image", "write_stdin", "web_search", "mcp__kinuvo__probe", "Read", "spawn_agent").withIndex()) {
            assertFalse(rig.requests.hook(hook("u$i", name, "{}")).allowed, name)
        }
        assertEquals(1, rig.policy.calls.size)
        assertTrue(rig.pending().isEmpty())
    } }

    test("a forged, foreign, malformed or replayed call is denied and never reaches the policy") { virtual {
        val rig = RequestsRig(this)
        rig.policy.verdict = { HarnessVerdict.Allow }
        assertFalse(rig.requests.hook(hook("t0", "Bash", bash("ls"))).allowed)
        rig.begin()
        val cases = listOf(
            hook("t1", "Bash", bash("ls"), thread = "other"), hook("t2", "Bash", bash("ls"), turn = "other"), hook("t3", "Bash", bash("ls"), extra = ""","agent_id":"sub-1""""),
            "not json", "[]", "{}", """{"hook_event_name":"PostToolUse","session_id":"th1","turn_id":"tu1","tool_name":"Bash","tool_input":{"command":"ls"},"tool_use_id":"t4"}""",
            hook("", "Bash", bash("ls")), hook("t5", "", bash("ls")), hook("t6", "Bash", "\"ls\""), """{"hook_event_name":"PreToolUse","tool_name":"Bash","tool_input":{"command":"ls"},"tool_use_id":"t7"}""",
        )
        for (text in cases) assertFalse(rig.requests.hook(text).allowed, text.take(60))
        assertTrue(rig.policy.calls.isEmpty())
        assertTrue(rig.requests.hook(hook("ok", "Bash", bash("ls"))).allowed)
        assertFalse(rig.requests.hook(hook("ok", "Bash", bash("ls"))).allowed)
        assertEquals(1, rig.policy.calls.size)
        assertEquals(ApprovalDecision.Decline, rig.requests.commandApproval(CommandApprovalRequest("th1", "tu1", "ok", command = "ls")))
    } }

    test("a call that arrives before its turn is bound waits for it, and a revoked run denies it") { virtual {
        val rig = RequestsRig(this)
        val unbound = CodexRun(RunId("r1"), RunKind.Chat()).also { it.bindThread("th1") }
        rig.policy.verdict = { HarnessVerdict.Allow }
        rig.begin(unbound)
        val waiting = async { rig.requests.hook(hook("t1", "Bash", bash("ls"))) }
        runCurrent()
        assertFalse(waiting.isCompleted)
        unbound.bindTurn("tu1")
        runCurrent()
        assertTrue(waiting.await().allowed)
        val second = CodexRun(RunId("r2"), RunKind.Chat()).also { it.bindThread("th1") }
        rig.begin(second)
        val revoked = async { rig.requests.hook(hook("t2", "Bash", bash("ls"))) }
        runCurrent()
        rig.requests.cancel()
        runCurrent()
        assertFalse(revoked.await().allowed)
    } }

    test("an Ask offers only Allow once and Deny, and only an allowed once answer runs the call") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        for ((i, case) in listOf("allow-once" to true, "deny" to false, null to false).withIndex()) {
            val reply = async { rig.requests.hook(hook("t$i", "Bash", bash("ls -la"))) }
            runCurrent()
            val approval = assertIs<PendingInteraction.HarnessApproval>(rig.pending().single())
            assertEquals("ls -la", approval.description)
            assertEquals(listOf("allow-once", "deny"), approval.options.map { it.id })
            rig.answer(case.first)
            runCurrent()
            assertEquals(case.second, reply.await().allowed, case.first)
        }
        assertEquals(2, rig.notices.size)
        assertTrue(rig.pending().isEmpty())
    } }

    test("a patch Ask shows every touched path in one Approval") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        val reply = async { rig.requests.hook(hook("t1", "apply_patch", patchInput("a.txt", "b.txt", "c.txt"))) }
        runCurrent()
        val approval = assertIs<PendingInteraction.HarnessApproval>(rig.pending().single())
        assertEquals("Edit a.txt, b.txt, c.txt", approval.description)
        assertEquals("t1", approval.toolCallId?.value)
        rig.answer("allow-once")
        runCurrent()
        assertTrue(reply.await().allowed)
    } }

    test("a Stop, an end, a loss or a close revokes a pending ask and denies it") { virtual {
        for (revoke in listOf<suspend (RequestsRig) -> Unit>({ it.requests.cancel() }, { it.requests.end(RunId("r1")) }, { it.requests.close() })) {
            val rig = RequestsRig(this)
            rig.begin()
            val reply = async { rig.requests.hook(hook("t1", "Bash", bash("ls"))) }
            runCurrent()
            assertEquals(1, rig.pending().size)
            revoke(rig)
            runCurrent()
            assertFalse(reply.await().allowed)
            assertTrue(rig.pending().isEmpty())
            assertFalse(rig.requests.hook(hook("t2", "Bash", bash("ls"))).allowed)
        }
    } }

    test("an Approval nobody answers is refused with a notice before the hook's own timeout") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        val reply = async { rig.requests.hook(hook("t1", "Bash", bash("ls"))) }
        advanceTimeBy(APPROVAL_WAIT_MILLIS - 1)
        runCurrent()
        assertEquals(1, rig.pending().size)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(APPROVAL_WAIT_MILLIS < HOOK_TIMEOUT_SECONDS * 1000)
        val result = reply.await()
        assertTrue(!result.allowed && "no answer" in result.body, result.body)
        assertTrue(rig.pending().isEmpty())
        assertTrue("no answer" in rig.notices.single().third)
    } }

    test("a hook that is cancelled, as when the helper times out, settles its ask and its call") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        val reply = async { rig.requests.hook(hook("t1", "Bash", bash("ls"))) }
        runCurrent()
        reply.cancel()
        runCurrent()
        assertTrue(rig.pending().isEmpty())
        assertEquals(ApprovalDecision.Decline, rig.requests.commandApproval(CommandApprovalRequest("th1", "tu1", "t1", command = "ls")))
    } }

    test("a command approval is accepted once, only for the exact action an allowed hook call recorded") { virtual {
        val rig = RequestsRig(this)
        rig.policy.verdict = { HarnessVerdict.Allow }
        rig.begin()
        assertTrue(rig.requests.hook(hook("t1", "Bash", bash("cat a.txt"))).allowed)
        fun request(item: String = "t1", command: String? = "/bin/zsh -c 'cat a.txt'", thread: String = "th1", turn: String = "tu1", approval: String? = null, kind: String? = "command", decisions: List<JsonElement>? = null, extra: JsonElement? = null, network: JsonElement? = null) =
            CommandApprovalRequest(thread, turn, item, kind, approval, command = command, availableDecisions = decisions, additionalPermissions = extra, networkApprovalContext = network)
        assertEquals(ApprovalDecision.Accept, rig.requests.commandApproval(request()))
        assertEquals(ApprovalDecision.Decline, rig.requests.commandApproval(request()), "the same callback twice")
        assertEquals(ApprovalDecision.Accept, rig.requests.commandApproval(request(approval = "second")), "another callback of the item")
        val before = rig.notices.size
        for (bad in listOf(
            request(item = "ghost"), request(command = "/bin/zsh -c 'cat b.txt'", approval = "x1"), request(thread = "other", approval = "x2"), request(turn = "other", approval = "x3"),
            request(kind = "humanCommand", approval = "x4"), request(kind = "writeStdin", approval = "x5"), request(extra = JsonObject(mapOf("network" to JsonPrimitive(true))), approval = "x6"),
            request(network = JsonObject(mapOf("host" to JsonPrimitive("example.com"))), approval = "x7"),
        )) assertEquals(ApprovalDecision.Decline, rig.requests.commandApproval(bad))
        assertEquals(before + 8, rig.notices.size)
        assertEquals(ApprovalDecision.Cancel, rig.requests.commandApproval(request(item = "ghost", decisions = listOf(JsonPrimitive("accept"), JsonPrimitive("cancel")))))
        assertEquals(ApprovalDecision.Decline, rig.requests.commandApproval(request(approval = "y", decisions = listOf(JsonPrimitive("decline")))), "accept is not offered")
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "t1")), "a command is not a patch")
    } }

    test("a denied or asked-and-refused call is never accepted, and nothing is accepted once the run ended") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.policy.verdict = { HarnessVerdict.Deny("no") }
        assertFalse(rig.requests.hook(hook("t1", "Bash", bash("ls"))).allowed)
        rig.policy.verdict = { HarnessVerdict.Allow }
        assertTrue(rig.requests.hook(hook("t2", "Bash", bash("ls"))).allowed)
        assertEquals(ApprovalDecision.Decline, rig.requests.commandApproval(CommandApprovalRequest("th1", "tu1", "t1", command = "ls")))
        rig.requests.end(RunId("r1"))
        assertEquals(ApprovalDecision.Decline, rig.requests.commandApproval(CommandApprovalRequest("th1", "tu1", "t2", command = "ls")))
    } }

    test("a patch approval is accepted once for an allowed patch, never with a grantRoot or for a command") { virtual {
        val rig = RequestsRig(this)
        rig.policy.verdict = { HarnessVerdict.Allow }
        rig.begin()
        assertTrue(rig.requests.hook(hook("p1", "apply_patch", patchInput("a.txt"))).allowed)
        assertTrue(rig.requests.hook(hook("c1", "Bash", bash("ls"))).allowed)
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "p1", grantRoot = "/work")))
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "c1")))
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "ghost")))
        assertEquals(ApprovalDecision.Accept, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "p1")))
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "p1")))
    } }

    test("a patch applied from inside a shell command is approved under the shell call's item id, once, and only if its own hook allowed it") { virtual {
        val rig = RequestsRig(this)
        rig.policy.verdict = { if (it.native?.paths.orEmpty().contains("no.txt") || it.native?.arguments.toString().contains("blocked")) HarnessVerdict.Deny("no") else HarnessVerdict.Allow }
        rig.begin()
        assertFalse(rig.requests.hook(hook("exec-0", "Bash", bash("blocked; apply_patch <<'EOF'"))).allowed)
        assertTrue(rig.requests.hook(hook("p0", "apply_patch", patchInput("a.txt"), extra = ""","parent_tool_use_id":"exec-0"""")).allowed)
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "exec-0")), "a patch under a denied shell call")
        assertTrue(rig.requests.hook(hook("exec-1", "Bash", bash("apply_patch <<'EOF'"))).allowed)
        assertTrue(rig.requests.hook(hook("p1", "apply_patch", patchInput("a.txt"), extra = ""","parent_tool_use_id":"exec-1"""")).allowed)
        assertTrue(rig.requests.hook(hook("exec-2", "Bash", bash("apply_patch <<'EOF'"))).allowed)
        assertFalse(rig.requests.hook(hook("p2", "apply_patch", patchInput("no.txt"), extra = ""","parent_tool_use_id":"exec-2"""")).allowed)
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "exec-2")), "the denied patch")
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "exec-1", grantRoot = "/work")))
        assertEquals(ApprovalDecision.Accept, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "exec-1")))
        assertEquals(ApprovalDecision.Decline, rig.requests.fileChangeApproval(FileChangeApprovalRequest("th1", "tu1", "exec-1")))
    } }

    test("a Kinuvo MCP call is recognised by Codex's sanitized tool name, and only for the run's tools") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.run.mcpTools = setOf("odd.name v2", "plain")
        assertEquals("odd_name_v2", callableName("odd.name v2"))
        assertEquals("a_b_", callableName("a-b."))
        assertTrue(rig.requests.hook(hook("m1", "mcp__kinuvo__odd_name_v2", "{}")).allowed)
        assertTrue(rig.requests.hook(hook("m2", "mcp__kinuvo__plain", "{}")).allowed)
        assertFalse(rig.requests.hook(hook("m3", "mcp__kinuvo__odd.name v2", "{}")).allowed)
        assertFalse(rig.requests.hook(hook("m4", "mcp__kinuvo__other", "{}")).allowed)
        assertFalse(rig.requests.hook(hook("m5", "mcp__other__plain", "{}")).allowed)
    } }

    test("a workspace MCP call is decided by the Policy as a native Mcp call identified by server and tool, and only for the run's listed tools") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.run.workspaceMcp = mapOf("my-ws" to setOf("do.it", "plain"), "kinuvo-tools" to setOf("x"))
        val input = """{"q":"v"}"""
        rig.policy.verdict = { HarnessVerdict.Allow }
        val allowed = rig.requests.hook(hook("w1", "mcp__my_ws__do_it", input))
        assertTrue(allowed.allowed)
        assertEquals(parse(input), allowed.output["updatedInput"])
        val call = rig.policy.calls.single()
        assertEquals("tool:codex.mcp/my-ws/do.it", call.native!!.identity.key)
        assertEquals(HarnessToolCategory.Mcp, call.native!!.category)
        assertEquals(parse(input), call.native!!.arguments)
        assertEquals(null, call.command)
        rig.policy.verdict = { HarnessVerdict.Deny("no ws") }
        val denied = rig.requests.hook(hook("w2", "mcp__my_ws__plain", "{}"))
        assertFalse(denied.allowed)
        assertEquals("no ws", denied.body)
        assertEquals(listOf("w2"), rig.notices.map { it.second })
        rig.policy.verdict = { HarnessVerdict.Allow }
        for ((i, name) in listOf("mcp__my_ws__other", "mcp__other__plain", "mcp__my-ws__plain", "mcp__my_ws__do.it", "mcp__kinuvo__x", "mcp__my_ws").withIndex()) {
            assertFalse(rig.requests.hook(hook("u$i", name, "{}")).allowed, name)
        }
        assertTrue(rig.requests.hook(hook("w3", "mcp__kinuvo_tools__x", "{}")).allowed)
        assertEquals(3, rig.policy.calls.size)
        assertTrue(rig.pending().isEmpty())
    } }

    test("a workspace MCP call that is Asked waits for Allow once, and its Approval names the server and tool") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.run.workspaceMcp = mapOf("ws" to setOf("t"))
        for ((i, case) in listOf("allow-once" to true, "deny" to false, null to false).withIndex()) {
            val reply = async { rig.requests.hook(hook("w$i", "mcp__ws__t", """{"repo":"a/b","token":"sk-abcdefghijkl","n":"${"x".repeat(500)}"}""")) }
            runCurrent()
            val approval = assertIs<PendingInteraction.HarnessApproval>(rig.pending().single())
            val description = approval.description.orEmpty()
            assertTrue(description.startsWith("""Call t on MCP server ws with {"repo":"a/b","token":[redacted],"""), description)
            assertTrue("sk-abcdefghijkl" !in description && description.length < 330, description)
            rig.answer(case.first)
            runCurrent()
            assertEquals(case.second, reply.await().allowed, case.first)
        }
        assertTrue(rig.pending().isEmpty())
    } }

    test("Codex's own question before a workspace MCP call is accepted once, only for a call the hook allowed") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.run.workspaceMcp = mapOf("my-ws" to setOf("do.it", "other"))
        fun question(server: String = "my-ws", turn: String? = "tu1", schema: String = """{"type":"object","properties":{}}""", meta: String = """{"codex_approval_kind":"mcp_tool_call","tool_name":"do.it"}""") =
            McpElicitationRequest("th1", turn, server, "form", parse(schema).jsonObject, parse(meta).jsonObject)
        assertFalse(rig.requests.mcpElicitation(question()), "before any call")
        rig.policy.verdict = { HarnessVerdict.Deny("no") }
        rig.requests.hook(hook("w0", "mcp__my_ws__do_it", "{}"))
        assertFalse(rig.requests.mcpElicitation(question()), "a denied call")
        rig.policy.verdict = { HarnessVerdict.Allow }
        rig.requests.hook(hook("w1", "mcp__my_ws__do_it", """{"a":1}"""))
        for (bad in listOf(
            question(server = "elsewhere"), question(turn = "tu2"), question(turn = null),
            question(schema = """{"type":"object","properties":{"password":{"type":"string"}}}"""), question(meta = "{}"),
            question(meta = """{"codex_approval_kind":"mcp_tool_call","tool_name":"other"}"""),
            question(meta = """{"codex_approval_kind":"mcp_tool_call","tool_name":"do.it","tool_params":{"a":2}}"""),
        )) assertFalse(rig.requests.mcpElicitation(bad), "$bad")
        assertTrue(rig.requests.mcpElicitation(question(meta = """{"codex_approval_kind":"mcp_tool_call","tool_name":"do.it","tool_params":{"a":1}}""")))
        assertFalse(rig.requests.mcpElicitation(question()), "the same call twice")
        rig.requests.hook(hook("w2", "mcp__my_ws__do_it", "{}"))
        rig.requests.end(rig.run.runId)
        assertFalse(rig.requests.mcpElicitation(question()), "after the run ended")
    } }

    test("a workspace call is refused when the run lists no workspace servers, and a Kinuvo-prefixed one never reaches the Policy") { virtual {
        val rig = RequestsRig(this)
        rig.begin()
        rig.policy.verdict = { HarnessVerdict.Allow }
        assertFalse(rig.requests.hook(hook("w1", "mcp__ws__t", "{}")).allowed)
        rig.run.workspaceMcp = mapOf("a-b" to setOf("t"), "a_b" to setOf("t"), "ws" to setOf("t"))
        assertFalse(rig.requests.hook(hook("w2", "mcp__a_b__t", "{}")).allowed, "two servers that sanitize alike are ambiguous")
        assertFalse(rig.requests.hook(hook("w3", "mcp__kinuvo__t", "{}")).allowed)
        assertTrue(rig.policy.calls.isEmpty())
        assertEquals(3, rig.notices.size)
    } }

    test("hosted web search is allowed only on a plain Allow, as a Network call without a URL") { virtual {
        val rig = RequestsRig(this)
        for ((verdict, expected) in listOf(HarnessVerdict.Allow to true, HarnessVerdict.Ask to false, HarnessVerdict.Deny("no") to false)) {
            rig.policy.verdict = { verdict }
            assertEquals(expected, rig.requests.webSearchAllowed(RunKind.Chat()))
        }
        rig.policy.verdict = { error("boom") }
        assertFalse(rig.requests.webSearchAllowed(RunKind.Chat()))
        val call = rig.policy.calls.first().native!!
        assertEquals(HarnessToolCategory.Network to "tool:codex/default/web_search", call.category to call.identity.key)
        assertEquals(null, call.url)
    } }

    test("Codex's shell wrapper around a command is recognised, other commands are not") {
        assertTrue(matches("cat a.txt", "cat a.txt"))
        assertTrue(matches("cat a.txt", "/bin/zsh -c 'cat a.txt'"))
        assertTrue(matches("echo 'x'", "/bin/bash -lc 'echo '\\''x'\\'''"))
        assertTrue(matches("echo \"x\"", "sh -c \"echo \\\"x\\\"\""))
        assertFalse(matches("cat a.txt", "/bin/zsh -c 'cat b.txt'"))
        assertFalse(matches("cat a.txt", "/bin/zsh -c 'cat a.txt; rm -rf /'"))
        assertFalse(matches("cat a.txt", "python -c 'cat a.txt'"))
        assertFalse(matches(null, "x"))
    }
}
