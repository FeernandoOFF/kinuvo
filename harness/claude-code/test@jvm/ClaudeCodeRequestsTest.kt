package kinuvo.harness.claudecode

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
import kinuvo.harness.McpServerDescriptor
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

private class RequestsRig(scope: TestScope) {
    val policy = StubPolicy()
    val notices = mutableListOf<SessionEntry.Notice>()
    val binding = SessionBinding.of(
        SessionId("s"),
        object : ExecutionSink {
            override suspend fun publish(event: AgentEvent) {}
            override suspend fun commit(entries: List<SessionEntry>) {}
        },
        HarnessSink { }, { _, _ -> }, scope.backgroundScope,
    )
    val requests = ClaudeCodeRequests(AgentRegistration(AgentId("a"), "Agent", "c", cwd = "/work"), binding, policy).also { it.notify = { _, notice -> notices += notice } }
    val run1 = ClaudeCodeRun(RunId("r1"), RunKind.Chat())

    suspend fun pending() = binding.state.snapshot().pending

    suspend fun answer(option: String?) {
        val value: JsonElement = option?.let { json("""{"optionId":"$it"}""") } ?: JsonNull
        assertTrue(requests.answer(pending().single().id, InteractionAnswer.Harness(value)))
    }
}

private fun hook(id: String, name: String, input: String, session: String? = "cli-1", extra: String = "") = IncomingRequest.HookCallback(
    POLICY_CALLBACK_ID,
    json("""{"hook_event_name":"PreToolUse","tool_name":"$name","tool_input":$input,"tool_use_id":"$id"${session?.let { ""","session_id":"$it"""" }.orEmpty()}$extra}"""),
    id,
)

private fun permission(id: String?, name: String, input: String, server: ClaudeCodeMcpProvenance? = null) = IncomingRequest.CanUseTool(name, json(input), id, null, null, server)

private fun JsonObject.decision() = this["hookSpecificOutput"]!!.jsonObject["permissionDecision"]!!.jsonPrimitive.content

private fun JsonObject.behavior() = this["behavior"]!!.jsonPrimitive.content

private const val READ = """{"file_path":"/work/a.txt"}"""
private const val BASH = """{"command":"echo hi"}"""

private suspend fun Test.ExecutionScope.virtual(block: suspend TestScope.() -> Unit) = with(testScope) { block() }

val ClaudeCodeRequestsTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("each enabled tool is decided by the policy: Allow, Ask and Deny become the hook's decision") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        val inputs = mapOf(
            "Bash" to BASH, "Read" to READ, "Glob" to """{"pattern":"*"}""", "Grep" to """{"pattern":"x"}""", "Edit" to """{"file_path":"/a","old_string":"a","new_string":"b"}""",
            "Write" to """{"file_path":"/a","content":"c"}""", "WebFetch" to """{"url":"https://example.com","prompt":"p"}""", "WebSearch" to """{"query":"q"}""",
        )
        var n = 0
        for ((name, input) in inputs) for ((verdict, expected) in listOf(HarnessVerdict.Allow to "allow", HarnessVerdict.Ask to "ask", HarnessVerdict.Deny("no") to "deny")) {
            rig.policy.verdict = { verdict }
            assertEquals(expected, rig.requests.hookCallback(hook("t${n++}", name, input)).decision(), "$name $expected")
        }
        assertEquals(24, rig.policy.calls.size)
        assertEquals(inputs.keys.map { "tool:claude-code/default/$it" }, rig.policy.calls.map { it.native!!.identity.key }.distinct())
        assertEquals(HarnessToolCategory.Execute, rig.policy.calls.first().native!!.category)
        assertEquals("echo hi", rig.policy.calls.first().command)
        assertEquals(8, rig.notices.size)
    } }

    test("a policy denial shows a bounded, sanitized notice") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.policy.verdict = { HarnessVerdict.Deny("blocked\u0000 by https://user:pw@example.com/secret " + "x".repeat(500)) }
        val reply = rig.requests.hookCallback(hook("t1", "Bash", BASH))
        val reason = reply["hookSpecificOutput"]!!.jsonObject["permissionDecisionReason"]!!.jsonPrimitive.content
        assertTrue(reason.length <= 200 && "pw" !in reason && "\u0000" !in reason && "example.com" in reason)
        assertEquals("harness-call-denied:t1", rig.notices.single().id)
    } }

    test("a policy failure is a denial, never an ask or an allow") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.policy.verdict = { error("boom") }
        assertEquals("deny", rig.requests.hookCallback(hook("t1", "Read", READ)).decision())
        assertEquals("deny", rig.requests.canUseTool(permission("t1", "Read", READ)).behavior())
        assertTrue(rig.pending().isEmpty())
    } }

    test("a Kinuvo MCP call is delegated only for the acknowledged descriptor, its tools and its dynamic server") { virtual {
        val rig = RequestsRig(this)
        val run = ClaudeCodeRun(RunId("r1"), RunKind.Chat(), McpServerDescriptor("http://127.0.0.1:1/mcp", "Bearer t", setOf("probe")))
        rig.requests.begin(run)
        val kinuvo = ClaudeCodeMcpProvenance("kinuvo", "dynamic")
        fun mcp(id: String, name: String, source: String = "dynamic", server: String = "kinuvo") =
            hook(id, name, "{}", extra = ""","mcp_server":{"name":"$server","source":"$source"}""")
        assertEquals("deny", rig.requests.hookCallback(mcp("t1", "mcp__kinuvo__probe")).decision())
        run.mcpAcknowledged = true
        assertEquals("allow", rig.requests.hookCallback(mcp("t2", "mcp__kinuvo__probe")).decision())
        assertEquals("deny", rig.requests.hookCallback(mcp("t3", "mcp__kinuvo__other")).decision())
        assertEquals("deny", rig.requests.hookCallback(mcp("t4", "mcp__kinuvo__probe", source = "user")).decision())
        assertEquals("deny", rig.requests.hookCallback(mcp("t5", "mcp__other__probe", server = "other")).decision())
        assertEquals("deny", rig.requests.hookCallback(hook("t6", "mcp__kinuvo__probe", "{}")).decision())
        assertEquals("deny", rig.requests.canUseTool(permission("t2", "mcp__kinuvo__probe", "{}")).behavior())
        assertEquals("deny", rig.requests.canUseTool(permission("t3", "mcp__kinuvo__other", "{}", kinuvo)).behavior())
        assertTrue(rig.policy.calls.isEmpty() && rig.pending().isEmpty())
        assertEquals("allow", rig.requests.hookCallback(mcp("t7", "mcp__kinuvo__probe")).decision())
        assertEquals("allow", rig.requests.canUseTool(permission("t7", "mcp__kinuvo__probe", "{}", kinuvo)).behavior())
        assertTrue(rig.pending().isEmpty())
    } }

    test("unknown callbacks and malformed hooks fail, which the CLI's onFailure block turns into a block") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        assertFailsWith<IllegalArgumentException> { rig.requests.hookCallback(IncomingRequest.HookCallback("other", json("{}"), null)) }
        assertFailsWith<IllegalArgumentException> { rig.requests.hookCallback(hook("t1", "Read", READ).copy(input = json("""{"hook_event_name":"PostToolUse"}"""))) }
        assertFailsWith<IllegalArgumentException> { rig.requests.hookCallback(hook("t1", "Read", READ).copy(toolUseId = "other")) }
        assertFailsWith<IllegalArgumentException> { rig.requests.hookCallback(hook("t1", "Read", "[]")) }
        assertFailsWith<IllegalArgumentException> { rig.requests.hookCallback(hook(" ", "Read", READ)) }
        assertFailsWith<UnsupportedOperationException> { rig.requests.mcpMessage(IncomingRequest.McpMessage("s", JsonObject(emptyMap()))) }
        assertTrue(rig.policy.calls.isEmpty())
    } }

    test("the skill shell hook always denies") { virtual {
        val reply = RequestsRig(this).requests.hookCallback(IncomingRequest.HookCallback(SKILL_DENY_CALLBACK_ID, json("""{"hook_event_name":"PreSkillShellCommand"}"""), null))
        assertEquals("deny", reply.decision())
        assertEquals("PreSkillShellCommand", reply["hookSpecificOutput"]!!.jsonObject["hookEventName"]!!.jsonPrimitive.content)
    } }

    test("unknown, disabled, MCP and malformed tools are refused without consulting the policy") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.policy.verdict = { HarnessVerdict.Allow }
        val refused = listOf("Agent" to "{}", "mcp__kinuvo__probe" to "{}", "Future" to "{}", "Bash" to """{"command":""}""", "Bash" to """{"command":"x","run_in_background":true}""")
        for ((i, call) in refused.withIndex()) assertEquals("deny", rig.requests.hookCallback(hook("t$i", call.first, call.second)).decision(), call.first)
        assertTrue(rig.policy.calls.isEmpty())
        assertEquals(5, rig.notices.size)
    } }

    test("calls outside an active run, from a subagent or from another CLI session are denied") { virtual {
        val rig = RequestsRig(this)
        rig.policy.verdict = { HarnessVerdict.Allow }
        assertEquals("deny", rig.requests.hookCallback(hook("t0", "Read", READ)).decision())
        rig.requests.begin(rig.run1)
        assertEquals("allow", rig.requests.hookCallback(hook("t1", "Read", READ)).decision())
        assertEquals("deny", rig.requests.hookCallback(hook("t2", "Read", READ, extra = ""","agent_id":"sub-1"""")).decision())
        assertEquals("deny", rig.requests.hookCallback(hook("t3", "Read", READ, session = "cli-2")).decision())
        assertEquals("allow", rig.requests.hookCallback(hook("t4", "Read", READ, session = null)).decision())
        rig.requests.end(RunId("r1"))
        assertEquals("deny", rig.requests.hookCallback(hook("t5", "Read", READ)).decision())
        assertEquals(2, rig.policy.calls.size)
    } }

    test("a can_use_tool request without a hook decision, or for a denied call, is denied without asking") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        assertEquals("deny", rig.requests.canUseTool(permission("t1", "Read", READ)).behavior())
        assertEquals("deny", rig.requests.canUseTool(permission(null, "Read", READ)).behavior())
        rig.policy.verdict = { HarnessVerdict.Deny("no") }
        rig.requests.hookCallback(hook("t2", "Read", READ))
        assertEquals("deny", rig.requests.canUseTool(permission("t2", "Read", READ)).behavior())
        assertTrue(rig.pending().isEmpty())
    } }

    test("a hook Ask raises one approval with allow once and deny only; allow once returns the unchanged input without updatedPermissions") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        assertEquals("ask", rig.requests.hookCallback(hook("t1", "Bash", BASH)).decision())
        val reply = async { rig.requests.canUseTool(permission("t1", "Bash", BASH)) }
        runCurrent()
        val approval = assertIs<PendingInteraction.HarnessApproval>(rig.pending().single())
        assertEquals("Bash", approval.title)
        assertEquals("t1", approval.toolCallId?.value)
        assertEquals("echo hi", approval.description)
        assertEquals(listOf("allow-once" to "allow_once", "deny" to "reject_once"), approval.options.map { it.id to it.kind })
        rig.answer("allow-once")
        runCurrent()
        val body = reply.await()
        assertEquals("allow", body.behavior())
        assertEquals(json(BASH), body["updatedInput"])
        assertFalse("updatedPermissions" in body)
        assertTrue(rig.pending().isEmpty())
        assertEquals("deny", rig.requests.canUseTool(permission("t1", "Bash", BASH)).behavior())
    } }

    test("deny and a skipped answer never allow") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        for ((i, option) in listOf("deny", null).withIndex()) {
            rig.requests.hookCallback(hook("t$i", "Read", READ))
            val reply = async { rig.requests.canUseTool(permission("t$i", "Read", READ)) }
            runCurrent()
            rig.answer(option)
            runCurrent()
            assertEquals("deny", reply.await().behavior())
        }
    } }

    test("a forged option is rejected and leaves the approval open") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("t1", "Read", READ))
        val reply = async { rig.requests.canUseTool(permission("t1", "Read", READ)) }
        runCurrent()
        val id = rig.pending().single().id
        for (forged in listOf("""{"optionId":"allow-always"}""", """{"optionId":"allow-once","extra":1}""", "{}", """{"optionId":3}""")) {
            assertFailsWith<IllegalArgumentException>(forged) { rig.requests.answer(id, InteractionAnswer.Harness(json(forged))) }
        }
        assertEquals(1, rig.pending().size)
        assertFalse(reply.isCompleted)
        rig.answer("allow-once")
        runCurrent()
        assertEquals("allow", reply.await().behavior())
    } }

    test("a changed name, input or id at can_use_tool is denied and raises nothing") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        val changes = listOf(Triple("Write", READ, true), Triple("Read", """{"file_path":"/work/other"}""", true), Triple("Read", """{"file_path":"/work/a.txt","x":1}""", true), Triple("Read", READ, false))
        for ((i, change) in changes.withIndex()) {
            rig.requests.hookCallback(hook("t$i", "Read", READ))
            assertEquals("deny", rig.requests.canUseTool(permission(if (change.third) "t$i" else "other", change.first, change.second)).behavior(), "$change")
        }
        assertTrue(rig.pending().isEmpty())
    } }

    test("object key order is not a change") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("t1", "Edit", """{"file_path":"/a","old_string":"a","new_string":"b"}"""))
        val reply = async { rig.requests.canUseTool(permission("t1", "Edit", """{"new_string":"b","old_string":"a","file_path":"/a"}""")) }
        runCurrent()
        rig.answer("allow-once")
        runCurrent()
        assertEquals("allow", reply.await().behavior())
    } }

    test("a reused tool use id is denied, in the same turn and in a later one, and it revokes the first call") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        assertEquals("ask", rig.requests.hookCallback(hook("t1", "Read", READ)).decision())
        assertEquals("deny", rig.requests.hookCallback(hook("t1", "Read", """{"file_path":"/work/other"}""")).decision())
        assertEquals("deny", rig.requests.canUseTool(permission("t1", "Read", READ)).behavior())
        rig.requests.end(RunId("r1"))
        rig.requests.begin(ClaudeCodeRun(RunId("r2"), RunKind.Chat()))
        assertEquals("deny", rig.requests.hookCallback(hook("t1", "Read", READ)).decision())
        assertEquals(1, rig.policy.calls.size)
    } }

    test("an Allow hook decision lets one unchanged can_use_tool through without asking") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.policy.verdict = { HarnessVerdict.Allow }
        rig.requests.hookCallback(hook("t1", "Read", READ))
        assertEquals("allow", rig.requests.canUseTool(permission("t1", "Read", READ)).behavior())
        assertEquals("deny", rig.requests.canUseTool(permission("t1", "Read", READ)).behavior())
        rig.requests.hookCallback(hook("t2", "Read", READ))
        assertEquals("deny", rig.requests.canUseTool(permission("t2", "Read", """{"file_path":"/x"}""")).behavior())
        assertTrue(rig.pending().isEmpty())
    } }

    test("parallel asks are answered independently") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("a", "Read", READ))
        rig.requests.hookCallback(hook("b", "Bash", BASH))
        val first = async { rig.requests.canUseTool(permission("a", "Read", READ)) }
        val second = async { rig.requests.canUseTool(permission("b", "Bash", BASH)) }
        runCurrent()
        assertEquals(2, rig.pending().size)
        val bash = rig.pending().single { (it as PendingInteraction.HarnessApproval).title == "Bash" }
        assertTrue(rig.requests.answer(bash.id, InteractionAnswer.Harness(json("""{"optionId":"deny"}"""))))
        runCurrent()
        assertEquals("deny", second.await().behavior())
        assertFalse(first.isCompleted)
        rig.answer("allow-once")
        runCurrent()
        assertEquals("allow", first.await().behavior())
    } }

    test("a Stop while the policy decides denies the call and never asks") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        val gate = CompletableDeferred<HarnessVerdict>()
        rig.policy.verdict = { gate.await() }
        val reply = async { rig.requests.hookCallback(hook("t1", "Read", READ)) }
        runCurrent()
        rig.requests.cancel()
        gate.complete(HarnessVerdict.Ask)
        runCurrent()
        assertEquals("deny", reply.await().decision())
        assertEquals("deny", rig.requests.canUseTool(permission("t1", "Read", READ)).behavior())
        assertTrue(rig.pending().isEmpty())
    } }

    test("a Stop before can_use_tool arrives denies it and every later call") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("t1", "Read", READ))
        rig.requests.cancel()
        assertEquals("deny", rig.requests.canUseTool(permission("t1", "Read", READ)).behavior())
        assertEquals("deny", rig.requests.hookCallback(hook("t2", "Read", READ)).decision())
        assertTrue(rig.pending().isEmpty())
    } }

    test("a Stop during a pending ask denies it, clears it, and the next turn works") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("t1", "Read", READ))
        val reply = async { rig.requests.canUseTool(permission("t1", "Read", READ)) }
        runCurrent()
        val id = rig.pending().single().id
        rig.requests.cancel()
        runCurrent()
        assertEquals("deny", reply.await().behavior())
        assertTrue(rig.pending().isEmpty())
        assertFalse(rig.requests.answer(id, InteractionAnswer.Harness(json("""{"optionId":"allow-once"}"""))))
        rig.requests.begin(ClaudeCodeRun(RunId("r2"), RunKind.Chat()))
        assertEquals("ask", rig.requests.hookCallback(hook("t2", "Read", READ)).decision())
    } }

    test("a Stop after the owner answered but before the reply is committed still denies") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("t1", "Read", READ))
        val reply = async { rig.requests.canUseTool(permission("t1", "Read", READ)) }
        runCurrent()
        rig.answer("allow-once")
        rig.requests.cancel()
        runCurrent()
        assertEquals("deny", reply.await().behavior())
    } }

    test("the end of a run denies its outstanding ask, and a later run's calls do not inherit it") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("t1", "Read", READ))
        val reply = async { rig.requests.canUseTool(permission("t1", "Read", READ)) }
        runCurrent()
        rig.requests.end(RunId("other"))
        runCurrent()
        assertFalse(reply.isCompleted)
        rig.requests.end(RunId("r1"))
        runCurrent()
        assertEquals("deny", reply.await().behavior())
        rig.requests.begin(ClaudeCodeRun(RunId("r2"), RunKind.Chat()))
        assertEquals("deny", rig.requests.canUseTool(permission("t1", "Read", READ)).behavior())
    } }

    test("a lost connection denies a pending ask") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("t1", "Read", READ))
        val reply = async { rig.requests.canUseTool(permission("t1", "Read", READ)) }
        runCurrent()
        rig.binding.broker.lost()
        runCurrent()
        assertEquals("deny", reply.await().behavior())
    } }

    test("close revokes permanently: a pending ask is denied and begin no longer reopens") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        rig.requests.hookCallback(hook("t1", "Read", READ))
        val reply = async { rig.requests.canUseTool(permission("t1", "Read", READ)) }
        runCurrent()
        rig.requests.close()
        runCurrent()
        assertEquals("deny", reply.await().behavior())
        rig.requests.begin(rig.run1)
        assertEquals("deny", rig.requests.hookCallback(hook("t2", "Read", READ)).decision())
        assertTrue(rig.pending().isEmpty())
    } }

    test("a denial that lands after its run ended shows no notice") { virtual {
        val rig = RequestsRig(this)
        rig.requests.begin(rig.run1)
        val gate = CompletableDeferred<HarnessVerdict>()
        rig.policy.verdict = { gate.await() }
        val reply = async { rig.requests.hookCallback(hook("t1", "Read", READ)) }
        runCurrent()
        rig.requests.end(RunId("r1"))
        gate.complete(HarnessVerdict.Deny("late"))
        runCurrent()
        assertEquals("deny", reply.await().decision())
        assertTrue(rig.notices.isEmpty())
    } }

    test("running out of tool use ids loses the generation") { virtual {
        val rig = RequestsRig(this)
        var exhausted = 0
        rig.requests.onExhausted = { exhausted++ }
        rig.requests.begin(rig.run1)
        rig.policy.verdict = { HarnessVerdict.Allow }
        for (i in 0 until 50_000) rig.requests.hookCallback(hook("t$i", "Read", READ))
        assertEquals(0, exhausted)
        assertEquals("deny", rig.requests.hookCallback(hook("last", "Read", READ)).decision())
        assertEquals(1, exhausted)
    } }
}
