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
}
