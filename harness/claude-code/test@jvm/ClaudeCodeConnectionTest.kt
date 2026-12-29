package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.Test
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.McpServerDescriptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlin.coroutines.coroutineContext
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
    var failCleanup = false
    var firstTailGate: CompletableDeferred<Unit>? = null
    private var tailCalls = 0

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

    override suspend fun stderrTail(): String {
        if (tailCalls++ == 0) firstTailGate?.await()
        if (failCleanup) throw java.io.IOException("tail unreadable")
        return stderr
    }

    override fun close() {
        closes++
        incoming.close()
        if (failCleanup) throw java.io.IOException("kill failed")
    }
}

private class BlockedReadChannel : ClaudeCodeChannel {
    private val unblocked = CompletableDeferred<Unit>()
    var closes = 0

    override suspend fun readLine(): String? = withContext(NonCancellable) { unblocked.await(); null }
    override suspend fun writeLine(line: String) {}
    override suspend fun stderrTail() = ""
    override fun close() { closes++; unblocked.complete(Unit) }
}

private class ScriptedHandler : ClaudeCodeRequestHandler {
    val hooks = mutableListOf<IncomingRequest.HookCallback>()
    var onHook: suspend (IncomingRequest.HookCallback) -> JsonObject = { json("""{"hookSpecificOutput":{"hookEventName":"PreToolUse","permissionDecision":"allow"}}""") }
    override suspend fun hookCallback(request: IncomingRequest.HookCallback): JsonObject { hooks += request; return onHook(request) }
    override suspend fun canUseTool(request: IncomingRequest.CanUseTool) = json("""{"behavior":"deny","message":"no","interrupt":false}""")
    override suspend fun mcpMessage(request: IncomingRequest.McpMessage) = json("""{"jsonrpc":"2.0","id":0,"result":{}}""")
}

private class Rig(scope: TestScope, val handler: ScriptedHandler = ScriptedHandler(), timeoutMillis: Long = 30_000, maxHandlers: Int = 64, maxOutputs: Int = 10_000) {
    val pipe = PipeChannel()
    private val ids = generateSequence(1) { it + 1 }.map { "r$it" }.iterator()
    val connection = ClaudeCodeConnection(pipe, handler, scope.backgroundScope, timeoutMillis, newId = { ids.next() }, maxConcurrentHandlers = maxHandlers, maxBufferedOutputs = maxOutputs)
}

private fun answered(frame: String, id: String) = frame.replace(Regex(""""request_id":"[^"]*""""), """"request_id":"$id"""")

private val descriptor = McpServerDescriptor("http://127.0.0.1:50011/mcp", "Bearer test-token", setOf("probe"))

private const val SET_APPLIED = """{"added":["kinuvo"],"removed":[],"errors":{}}"""

private fun settings(effective: String = "{}", sources: String = "[]", state: String = "ok") =
    """{"effective":$effective,"sources":$sources,"served_settings_state":"$state","applied":{}}"""

private fun managed(settings: String) = """[{"source":"policySettings","settings":$settings}]"""

private suspend fun Test.ExecutionScope.virtual(block: suspend TestScope.() -> Unit) = with(testScope) { block() }

private val hookMatchers = mapOf("PreToolUse" to listOf(HookMatcher(".*", listOf("kinuvo-policy"), 30, HookFailure.Block)))

private fun listing(rows: List<Pair<String, String>> = emptyList(), policy: String = "", extra: String = "") =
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

    test("a close whose stderr wait outlasts the end of output is still Closed, never Eof") { virtual {
        val rig = Rig(this)
        val gate = CompletableDeferred<Unit>()
        rig.pipe.firstTailGate = gate
        val closing = launch { rig.connection.close() }
        runCurrent()
        assertTrue(!rig.connection.lost.isCompleted)
        gate.complete(Unit)
        closing.join()
        assertEquals(ClaudeCodeLost.Reason.Closed, rig.connection.lost.await().reason)
        assertEquals(1, rig.pipe.closes)
    } }

    test("a channel whose close or stderr tail throws still ends the connection") { virtual {
        val rig = Rig(this)
        rig.pipe.failCleanup = true
        rig.connection.close()
        assertEquals(ClaudeCodeLost.Reason.Closed, rig.connection.lost.await().reason)
        assertFailsWith<ClaudeCodeLostException> { rig.connection.request(ClaudeCodeRequest.Interrupt) }
    } }

    test("cancelling the connection's scope loses it, so pending requests and waiters do not hang") { virtual {
        val outer = CoroutineScope(coroutineContext + Job())
        val pipe = PipeChannel()
        val connection = ClaudeCodeConnection(pipe, ScriptedHandler(), outer)
        val request = async { runCatching { connection.request(ClaudeCodeRequest.Interrupt) } }
        runCurrent()
        outer.cancel()
        runCurrent()
        assertEquals(ClaudeCodeLost.Reason.Closed, connection.lost.await().reason)
        assertIs<ClaudeCodeLostException>(request.await().exceptionOrNull())
        assertEquals(1, pipe.closes)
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

    test("hook verification accepts the real listing, which has no hooks") { virtual {
        val rig = Rig(this)
        val verified = async { rig.connection.verifyHooks() }
        runCurrent()
        assertEquals(json("""{"type":"control_request","request_id":"r1","request":{"subtype":"get_hooks_listing"}}"""), rig.pipe.nextWritten())
        rig.pipe.emit(answered(REAL_HOOKS_LISTING, "r1"))
        verified.await()
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    for ((name, body) in listOf(
        "a user hook is listed" to listing(listOf("PreToolUse" to "userSettings")),
        "a plugin hook is listed" to listing(listOf("PostToolUse" to "pluginHook")),
        "a session hook is listed" to listing(listOf("PreToolUse" to "sessionHook")),
        "a registration is listed from policy" to listing(listOf("PreSkillShellCommand" to "policySettings")),
        "an event is listed" to listing(extra = "").replace("\"events\":[]", "\"events\":[\"PreToolUse\"]"),
        "managed hooks exist" to listing(policy = "").replace("\"policyHookCount\":0", "\"policyHookCount\":1"),
        "managed hooks only is set" to listing().replace("\"managedOnly\":false", "\"managedOnly\":true"),
        "plugin only is set" to listing().replace("\"pluginOnly\":false", "\"pluginOnly\":true"),
        "all hooks are disabled" to listing().replace("\"allDisabled\":false", "\"allDisabled\":true"),
        "policy is disabled" to listing().replace("\"disabledByPolicy\":false", "\"disabledByPolicy\":true"),
        "policy is unreadable" to listing(policy = ""","policyUnreadable":true"""),
        "safe mode is on" to listing(extra = ""","safeMode":{"managedHooksStillApply":true,"exitHint":"x"}"""),
        "bare mode is on" to listing(extra = ""","bareMode":{"exitHint":"x"}"""),
        "settings had errors" to listing(extra = ""","errors":[{"file":"x"}]"""),
        "a row is disabled" to listing(listOf("PreToolUse" to "sessionHook")).replace("\"type\":\"callback\"", "\"type\":\"callback\",\"disabled\":true"),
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

    test("settings verification accepts the real managed policy, an empty one and a personal plan") { virtual {
        val rig = Rig(this)
        val verified = async { rig.connection.verifySettings() }
        runCurrent()
        assertEquals(json("""{"type":"control_request","request_id":"r1","request":{"subtype":"get_settings"}}"""), rig.pipe.nextWritten())
        rig.pipe.emit(answered(REAL_SETTINGS, "r1"))
        verified.await()
        val empty = async { rig.connection.verifySettings() }
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(successFrame("r2", settings()))
        empty.await()
        val personal = async { rig.connection.verifySettings() }
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(successFrame("r3", settings(state = "ineligible")))
        personal.await()
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    val allowedPolicy = """{"permissions":{"deny":["Read(./.env)"],"ask":["Bash(*)"],"disableBypassPermissionsMode":"disable"},"model":"haiku","forceLoginOrgUUID":"o","cleanupPeriodDays":7}"""
    for ((name, body) in listOf(
        "a user source is present" to settings(sources = """[{"source":"userSettings","settings":{}}]"""),
        "a project source is present" to settings(sources = """[{"source":"policySettings","settings":{}},{"source":"projectSettings","settings":{}}]"""),
        "the policy is inaccessible" to settings(state = "error"),
        "an ineligible login still serves a policy" to settings(sources = managed("{}"), state = "ineligible"),
        "an ineligible login has a setting that is not allowed" to settings("""{"env":{"X":"1"}}""", state = "ineligible"),
        "hooks are set" to settings("""{"hooks":{"PreToolUse":[]}}""", managed("""{"hooks":{}}""")),
        "a managed source sets hooks" to settings("{}", managed("""{"hooks":{}}""")),
        "plugins are enabled" to settings("""{"enabledPlugins":{"x":true}}"""),
        "env overrides a switch" to settings("""{"env":{"CLAUDE_CODE_DISABLE_BACKGROUND_TASKS":"0"}}"""),
        "an api key helper is set" to settings("""{"apiKeyHelper":"./key.sh"}"""),
        "a status line command is set" to settings("""{"statusLine":{"type":"command","command":"x"}}"""),
        "permissions allow a tool" to settings("""{"permissions":{"allow":["Bash(*)"]}}"""),
        "a default mode is set" to settings("""{"permissions":{"defaultMode":"bypassPermissions"}}"""),
        "bypass mode is not disabled" to settings("""{"permissions":{"disableBypassPermissionsMode":"enable"}}"""),
        "a deny rule is not text" to settings("""{"permissions":{"deny":[{"x":1}]}}"""),
        "permissions are not an object" to settings("""{"permissions":["Bash"]}"""),
        "the state is absent" to """{"effective":{},"sources":[]}""",
        "the settings are empty" to "{}",
    )) test("settings verification fails closed when $name") { virtual {
        val rig = Rig(this)
        val verified = async { runCatching { rig.connection.verifySettings() } }
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(successFrame("r1", body))
        assertIs<ClaudeCodeInitializeRefused>(verified.await().exceptionOrNull())
        assertEquals(ClaudeCodeLost.Reason.ProtocolFailure, rig.connection.lost.await().reason)
        assertTrue(rig.pipe.closes > 0)
    } }

    test("settings verification accepts every allowlisted key") { virtual {
        val rig = Rig(this)
        val verified = async { rig.connection.verifySettings() }
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(successFrame("r1", settings(allowedPolicy, managed(allowedPolicy))))
        verified.await()
    } }

    test("the MCP server is accepted only as the pinned CLI reports it") { virtual {
        val rig = Rig(this)
        val applied = async { rig.connection.replaceMcp(descriptor) }
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(successFrame("r1", SET_APPLIED))
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(answered(REAL_MCP_STATUS, "r2"))
        applied.await()
    } }

    for ((name, status) in listOf(
        "the source is absent" to REAL_MCP_STATUS.replace(""","source":"dynamic"""", ""),
        "the source is another" to REAL_MCP_STATUS.replace(""","source":"dynamic"""", ""","source":"user""""),
        "the Authorization is absent" to REAL_MCP_STATUS.replace(""","headers":{"Authorization":"Bearer test-token"}""", ""),
        "the Authorization differs" to REAL_MCP_STATUS.replace("Bearer test-token", "Bearer other"),
        "the url differs" to REAL_MCP_STATUS.replace("127.0.0.1:50011", "127.0.0.1:50012"),
        "the server is not connected" to REAL_MCP_STATUS.replace("\"connected\"", "\"failed\""),
    )) test("the MCP server is refused when $name") { virtual {
        val rig = Rig(this)
        val applied = async { runCatching { rig.connection.replaceMcp(descriptor) } }
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(successFrame("r1", SET_APPLIED))
        runCurrent()
        rig.pipe.nextWritten()
        rig.pipe.emit(answered(status, "r2"))
        assertIs<ClaudeCodeMcpRefused>(applied.await().exceptionOrNull())
    } }

    test("overflowing the output buffer loses the connection") { virtual {
        val rig = Rig(this, maxOutputs = 2)
        runCurrent()
        repeat(3) { rig.pipe.emit(STREAM_EVENT) }
        val lost = rig.connection.lost.await()
        assertEquals(ClaudeCodeLost.Reason.ProtocolFailure, lost.reason)
        assertEquals("Output buffer overflowed", lost.detail)
        assertTrue(rig.pipe.closes > 0)
        assertEquals(2, rig.connection.messages.toList().size)
    } }

    test("more concurrent requests than allowed lose the connection and cancel the running ones") { virtual {
        val gate = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val handler = ScriptedHandler().apply { onHook = { try { gate.await(); json("{}") } catch (e: CancellationException) { cancelled.complete(Unit); throw e } } }
        val rig = Rig(this, handler, maxHandlers = 2)
        runCurrent()
        fun hook(id: String) = rig.pipe.emit("""{"type":"control_request","request_id":"$id","request":{"subtype":"hook_callback","callback_id":"kinuvo-policy","input":{}}}""")
        hook("c1")
        hook("c2")
        runCurrent()
        hook("c3")
        val lost = rig.connection.lost.await()
        assertEquals("Too many concurrent requests", lost.detail)
        cancelled.await()
        assertEquals(2, handler.hooks.size)
    } }

    test("cancelling the owning scope ends a connection stuck in a blocking read") { virtual {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val channel = BlockedReadChannel()
        val connection = ClaudeCodeConnection(channel, ScriptedHandler(), owner)
        val caller = async { runCatching { connection.request(ClaudeCodeRequest.Interrupt) } }
        runCurrent()
        owner.cancel()
        runCurrent()
        assertEquals(1, channel.closes)
        assertTrue(connection.lost.isCompleted)
        assertEquals(ClaudeCodeLost.Reason.Closed, connection.lost.await().reason)
        assertIs<ClaudeCodeLostException>(caller.await().exceptionOrNull())
    } }

    test("a scope cancelled before the read loop starts still closes the channel and completes lost") { virtual {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val channel = BlockedReadChannel()
        val connection = ClaudeCodeConnection(channel, ScriptedHandler(), owner)
        owner.cancel()
        runCurrent()
        assertEquals(1, channel.closes)
        assertTrue(connection.lost.isCompleted)
        assertEquals(ClaudeCodeLost.Reason.Closed, connection.lost.await().reason)
    } }

    test("a request cancelled while the state lock is held still sends control_cancel_request") { virtual {
        val rig = Rig(this)
        val request = launch { rig.connection.request(ClaudeCodeRequest.Interrupt) }
        runCurrent()
        rig.pipe.nextWritten()
        rig.connection.stateLock.lock()
        request.cancel()
        runCurrent()
        rig.connection.stateLock.unlock()
        runCurrent()
        assertEquals(json("""{"type":"control_cancel_request","request_id":"r1"}"""), rig.pipe.written.tryReceive().getOrNull()?.let(::json))
    } }
}
