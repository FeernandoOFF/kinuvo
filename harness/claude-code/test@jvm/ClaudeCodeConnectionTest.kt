package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.Test
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class PipeChannel(var stderr: String = "") : ClaudeCodeChannel {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    val written = Channel<String>(Channel.UNLIMITED)
    var closes = 0

    fun emit(line: String) { incoming.trySend(line) }
    fun eof() { incoming.close() }
    fun fail(cause: Throwable) { incoming.close(cause) }

    suspend fun nextWritten(): JsonObject = json(written.receive())

    override suspend fun readLine(): String? {
        val result = incoming.receiveCatching()
        result.exceptionOrNull()?.let { throw it }
        return result.getOrNull()
    }

    override suspend fun writeLine(line: String) { written.send(line) }

    override suspend fun stderrTail() = stderr

    override fun close() {
        closes++
        incoming.close()
    }
}

private class ScriptedHandler : ClaudeCodeRequestHandler {
    val hooks = mutableListOf<IncomingRequest.HookCallback>()
    var onHook: suspend (IncomingRequest.HookCallback) -> JsonObject = { json("""{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"allow"}}""") }
    override suspend fun hookCallback(request: IncomingRequest.HookCallback): JsonObject { hooks += request; return onHook(request) }
    override suspend fun canUseTool(request: IncomingRequest.CanUseTool) = json("""{"behavior":"deny","message":"no","interrupt":false}""")
    override suspend fun mcpMessage(request: IncomingRequest.McpMessage) = json("""{"jsonrpc":"2.0","id":0,"result":{}}""")
}

private class Rig(scope: TestScope, val handler: ScriptedHandler = ScriptedHandler(), timeoutMillis: Long = 30_000) {
    val pipe = PipeChannel()
    private val ids = generateSequence(1) { it + 1 }.map { "r$it" }.iterator()
    val connection = ClaudeCodeConnection(pipe, handler, scope.backgroundScope, timeoutMillis, newId = { ids.next() })
}

private suspend fun Test.ExecutionScope.virtual(block: suspend TestScope.() -> Unit) = with(testScope) { block() }

private val hookMatchers = mapOf("PreToolUse" to listOf(HookMatcher(".*", listOf("kinuvo-policy"), 30, HookFailure.Block)))

private fun listing(rows: List<Pair<String, String>> = PolicyHooks.keys.map { it to "sessionHook" }, policy: String = "", extra: String = "") =
    """{"events":[],"eventCatalog":[],"hooks":[${rows.joinToString(",") { """{"event":"${it.first}","matcher":"","source":"${it.second}","type":"callback"}""" }}],""" +
        """"policy":{"disabledByPolicy":false,"managedOnly":false,"pluginOnly":false,"allDisabled":false,"policyHookCount":0$policy}$extra}"""

val ClaudeCodeConnectionTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("responses are matched to requests by id, in any order") { virtual {
        val rig = Rig(this)
        val first = async { rig.connection.request(ClaudeCodeRequest.SetModel("a")) }
        val second = async { rig.connection.request(ClaudeCodeRequest.SetModel("b")) }
        runCurrent()
        assertEquals("r1", rig.pipe.nextWritten()["request_id"]?.let { (it as JsonPrimitive).content })
        assertEquals("r2", rig.pipe.nextWritten()["request_id"]?.let { (it as JsonPrimitive).content })
        rig.pipe.emit(successFrame("r2", """{"who":"second"}"""))
        rig.pipe.emit(successFrame("r1", """{"who":"first"}"""))
        assertEquals(JsonPrimitive("first"), first.await()["who"])
        assertEquals(JsonPrimitive("second"), second.await()["who"])
    } }

    test("an error response fails only its request") { virtual {
        val rig = Rig(this)
        val failing = async { runCatching { rig.connection.request(ClaudeCodeRequest.Interrupt) } }
        val fine = async { rig.connection.request(ClaudeCodeRequest.Interrupt) }
        runCurrent()
        rig.pipe.emit(errorFrame("r1", "refused"))
        rig.pipe.emit(successFrame("r2"))
        assertEquals("refused", failing.await().exceptionOrNull()?.message)
        assertEquals(0, fine.await().size)
    } }

    test("a response with an unknown id is ignored") { virtual {
        val rig = Rig(this)
        val request = async { rig.connection.request(ClaudeCodeRequest.Interrupt) }
        runCurrent()
        rig.pipe.emit(successFrame("stale"))
        rig.pipe.emit(successFrame("r1"))
        assertEquals(0, request.await().size)
    } }

    test("cancelling a request sends control_cancel_request") { virtual {
        val rig = Rig(this)
        val request = launch { rig.connection.request(ClaudeCodeRequest.Interrupt) }
        runCurrent()
        rig.pipe.nextWritten()
        request.cancel()
        runCurrent()
        assertEquals(json("""{"type":"control_cancel_request","request_id":"r1"}"""), rig.pipe.nextWritten())
        rig.pipe.emit(successFrame("r1"))
        runCurrent()
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    test("a request that times out is cancelled on the wire") { virtual {
        val rig = Rig(this, timeoutMillis = 1_000)
        assertFailsWith<ClaudeCodeTimeoutException> { rig.connection.request(ClaudeCodeRequest.Interrupt) }
        rig.pipe.nextWritten()
        assertEquals(json("""{"type":"control_cancel_request","request_id":"r1"}"""), rig.pipe.nextWritten())
    } }

    test("a hook callback reaches the handler and is answered") { virtual {
        val rig = Rig(this)
        rig.pipe.emit(HOOK_CALLBACK)
        val reply = rig.pipe.nextWritten()
        assertEquals("kinuvo-policy", rig.handler.hooks.single().callbackId)
        assertEquals(
            json("""{"type":"control_response","response":{"subtype":"success","request_id":"cli-1","response":{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"allow"}}}}"""),
            reply,
        )
    } }

    test("can_use_tool and mcp_message are answered") { virtual {
        val rig = Rig(this)
        rig.pipe.emit("""{"type":"control_request","request_id":"p1","request":{"subtype":"can_use_tool","tool_name":"Edit","input":{}}}""")
        assertEquals(json("""{"type":"control_response","response":{"subtype":"success","request_id":"p1","response":{"behavior":"deny","message":"no","interrupt":false}}}"""), rig.pipe.nextWritten())
        rig.pipe.emit(VERIFIED_MCP_MESSAGE)
        val reply = rig.pipe.nextWritten()
        assertEquals(json("""{"jsonrpc":"2.0","id":0,"result":{}}"""), (reply["response"] as JsonObject)["response"]!!.let { it as JsonObject }["mcp_response"])
    } }

    test("an unknown incoming subtype gets an error reply") { virtual {
        val rig = Rig(this)
        rig.pipe.emit("""{"type":"control_request","request_id":"x1","request":{"subtype":"elicitation","message":"m"}}""")
        val reply = rig.pipe.nextWritten()["response"] as JsonObject
        assertEquals(JsonPrimitive("error"), reply["subtype"])
        assertEquals(JsonPrimitive("x1"), reply["request_id"])
        assertTrue((reply["error"] as JsonPrimitive).content.contains("elicitation"))
        assertTrue(rig.handler.hooks.isEmpty())
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    test("a failing handler gets an error reply, never a success") { virtual {
        val rig = Rig(this)
        rig.handler.onHook = { error("policy exploded") }
        rig.pipe.emit(HOOK_CALLBACK)
        val reply = rig.pipe.nextWritten()["response"] as JsonObject
        assertEquals(JsonPrimitive("error"), reply["subtype"])
        assertEquals(JsonPrimitive("policy exploded"), reply["error"])
    } }

    test("control_cancel_request cancels the running handler and sends no reply") { virtual {
        val rig = Rig(this)
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        rig.handler.onHook = {
            started.complete(Unit)
            try { awaitCancellation() } finally { cancelled.complete(Unit) }
        }
        rig.pipe.emit(HOOK_CALLBACK)
        started.await()
        rig.pipe.emit("""{"type":"control_cancel_request","request_id":"cli-1"}""")
        cancelled.await()
        runCurrent()
        assertTrue(rig.pipe.written.tryReceive().isFailure)
    } }

    test("output messages are exposed in order") { virtual {
        val rig = Rig(this)
        val collected = async { rig.connection.messages.toList() }
        runCurrent()
        for (line in listOf(SYSTEM_INIT, STREAM_EVENT, """{"type":"keep_alive"}""", ASSISTANT, RESULT)) rig.pipe.emit(line)
        rig.pipe.eof()
        assertEquals(
            listOf(OutputMessage.SystemInit::class, OutputMessage.StreamEvent::class, OutputMessage.Assistant::class, OutputMessage.Result::class),
            collected.await().map { it::class },
        )
    } }

    test("end of input fails pending requests and signals lost exactly once") { virtual {
        val rig = Rig(this)
        val pending = async { runCatching { rig.connection.request(ClaudeCodeRequest.Interrupt) } }
        runCurrent()
        rig.pipe.stderr = "bye"
        rig.pipe.eof()
        val failure = assertIs<ClaudeCodeLostException>(pending.await().exceptionOrNull())
        val lost = rig.connection.lost.await()
        assertEquals(ClaudeCodeLost.Reason.Eof, lost.reason)
        assertEquals("bye", lost.stderrTail)
        assertEquals(lost, failure.lost)
        assertFailsWith<ClaudeCodeLostException> { rig.connection.request(ClaudeCodeRequest.Interrupt) }
        rig.connection.close()
        assertEquals(lost, rig.connection.lost.await())
        assertEquals(ClaudeCodeLost.Reason.Eof, rig.connection.lost.await().reason)
    } }

    test("a protocol failure from the transport is lost and closes the channel") { virtual {
        val rig = Rig(this)
        val pending = async { runCatching { rig.connection.request(ClaudeCodeRequest.Interrupt) } }
        runCurrent()
        rig.pipe.fail(ClaudeCodeProtocolException("Line exceeds 10 bytes"))
        assertIs<ClaudeCodeLostException>(pending.await().exceptionOrNull())
        assertEquals(ClaudeCodeLost.Reason.ProtocolFailure, rig.connection.lost.await().reason)
        assertTrue(rig.pipe.closes > 0)
    } }

    test("a malformed line is a protocol failure") { virtual {
        val rig = Rig(this)
        rig.pipe.emit("{broken")
        assertEquals(ClaudeCodeLost.Reason.ProtocolFailure, rig.connection.lost.await().reason)
    } }

    test("close signals lost as closed") { virtual {
        val rig = Rig(this)
        val pending = async { runCatching { rig.connection.request(ClaudeCodeRequest.Interrupt) } }
        runCurrent()
        rig.connection.close()
        assertIs<ClaudeCodeLostException>(pending.await().exceptionOrNull())
        assertEquals(ClaudeCodeLost.Reason.Closed, rig.connection.lost.await().reason)
    } }

    test("initialize sends hooks and accepts a confirmed response") { virtual {
        val rig = Rig(this)
        val response = async { rig.connection.initialize(hookMatchers, listOf("kinuvo")) }
        runCurrent()
        assertEquals(
            json("""{"type":"control_request","request_id":"r1","request":{"subtype":"initialize","hooks":{"PreToolUse":[{"matcher":".*","hookCallbackIds":["kinuvo-policy"],"timeout":30,"onFailure":"block"}]},"sdkMcpServers":["kinuvo"]}}"""),
            rig.pipe.nextWritten(),
        )
        rig.pipe.emit(successFrame("r1", VERIFIED_INITIALIZE_RESPONSE))
        assertEquals("2.1.341", response.await().claudeCodeVersion)
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    for ((name, body) in listOf(
        "hooks were not applied" to VERIFIED_INITIALIZE_RESPONSE.replace("\"hooks_applied\": true", "\"hooks_applied\": false"),
        "hooks_applied is absent" to VERIFIED_INITIALIZE_RESPONSE.replace("\"hooks_applied\": true,", ""),
        "onFailure is unsupported" to VERIFIED_INITIALIZE_RESPONSE.replace("\"hook_on_failure_supported\": true", "\"hook_on_failure_supported\": false"),
        "onFailure support is absent" to VERIFIED_INITIALIZE_RESPONSE.replace("\"hook_on_failure_supported\": true,", ""),
        "the response is empty" to "{}",
        "the version is not supported" to VERIFIED_INITIALIZE_RESPONSE.replace("2.1.341", "9.9.9"),
        "the version is absent" to VERIFIED_INITIALIZE_RESPONSE.replace("\"claude_code_version\": \"2.1.341\",", ""),
        "the permission mode is not default" to VERIFIED_INITIALIZE_RESPONSE.replace("\"current_permission_mode\": \"default\"", "\"current_permission_mode\": \"acceptEdits\""),
        "the permission mode is absent" to VERIFIED_INITIALIZE_RESPONSE.replace("\"current_permission_mode\": \"default\",", ""),
        "the session is not idle" to VERIFIED_INITIALIZE_RESPONSE.replace("\"session_state\": \"idle\"", "\"session_state\": \"running\""),
        "the session state is absent" to VERIFIED_INITIALIZE_RESPONSE.replace("\"session_state\": \"idle\",", ""),
        "background tasks run" to VERIFIED_INITIALIZE_RESPONSE.replace("\"background_tasks\": 0", "\"background_tasks\": 1"),
        "crons are scheduled" to VERIFIED_INITIALIZE_RESPONSE.replace("\"session_crons\": 0", "\"session_crons\": 2"),
        "it is busy" to VERIFIED_INITIALIZE_RESPONSE.replace("\"busy\": false", "\"busy\": true"),
        "work in flight is absent" to VERIFIED_INITIALIZE_RESPONSE.replace(Regex(""",\s*"work_in_flight": \{[^}]*\}"""), ""),
    )) test("initialize fails closed when $name") { virtual {
        val rig = Rig(this)
        val response = async { runCatching { rig.connection.initialize(hookMatchers) } }
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(successFrame("r1", body))
        assertIs<ClaudeCodeInitializeRefused>(response.await().exceptionOrNull())
        assertEquals(ClaudeCodeLost.Reason.ProtocolFailure, rig.connection.lost.await().reason)
        assertTrue(rig.pipe.closes > 0)
    } }

    test("hook verification accepts exactly the host's registrations") { virtual {
        val rig = Rig(this)
        val verified = async { rig.connection.verifyHooks() }
        runCurrent()
        assertEquals(json("""{"type":"control_request","request_id":"r1","request":{"subtype":"get_hooks_listing"}}"""), rig.pipe.nextWritten())
        rig.pipe.emit(successFrame("r1", listing()))
        verified.await()
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    for ((name, body) in listOf(
        "a user hook is listed" to listing(PolicyHooks.keys.map { it to "sessionHook" } + ("PreToolUse" to "userSettings")),
        "a plugin hook is listed" to listing(PolicyHooks.keys.map { it to "sessionHook" } + ("PostToolUse" to "pluginHook")),
        "a registration is missing" to listing(listOf("PreToolUse" to "sessionHook")),
        "a registration is listed twice" to listing(PolicyHooks.keys.map { it to "sessionHook" } + ("PreToolUse" to "sessionHook")),
        "a registration comes from another source" to listing(listOf("PreToolUse" to "sessionHook", "PreSkillShellCommand" to "policySettings")),
        "managed hooks exist" to listing(policy = "").replace("\"policyHookCount\":0", "\"policyHookCount\":1"),
        "managed hooks only is set" to listing().replace("\"managedOnly\":false", "\"managedOnly\":true"),
        "plugin only is set" to listing().replace("\"pluginOnly\":false", "\"pluginOnly\":true"),
        "all hooks are disabled" to listing().replace("\"allDisabled\":false", "\"allDisabled\":true"),
        "policy is disabled" to listing().replace("\"disabledByPolicy\":false", "\"disabledByPolicy\":true"),
        "policy is unreadable" to listing(policy = ""","policyUnreadable":true"""),
        "safe mode is on" to listing(extra = ""","safeMode":{"managedHooksStillApply":true,"exitHint":"x"}"""),
        "bare mode is on" to listing(extra = ""","bareMode":{"exitHint":"x"}"""),
        "settings had errors" to listing(extra = ""","errors":[{"file":"x"}]"""),
        "a row is disabled" to listing().replace("\"type\":\"callback\"", "\"type\":\"callback\",\"disabled\":true"),
        "the policy is missing" to """{"hooks":[]}""",
        "the listing is empty" to "{}",
    )) test("hook verification fails closed when $name") { virtual {
        val rig = Rig(this)
        val verified = async { runCatching { rig.connection.verifyHooks() } }
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(successFrame("r1", body))
        assertIs<ClaudeCodeInitializeRefused>(verified.await().exceptionOrNull())
        assertEquals(ClaudeCodeLost.Reason.ProtocolFailure, rig.connection.lost.await().reason)
        assertTrue(rig.pipe.closes > 0)
    } }
}
