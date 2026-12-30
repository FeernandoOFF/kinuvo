package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.Test
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext
import kotlin.test.assertNull
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class PipeChannel(var stderr: String = "") : CodexChannel {
    private val incoming = Channel<String>(Channel.UNLIMITED)
    val written = Channel<String>(Channel.UNLIMITED)
    var closes = 0
    var failWrites = false
    var firstTailGate: CompletableDeferred<Unit>? = null
    var stuckWrite: CompletableDeferred<Unit>? = null
    var failCleanup = false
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

    override suspend fun writeLine(line: String) {
        if (failWrites) throw java.io.IOException("broken pipe")
        stuckWrite?.await()
        written.send(line)
    }

    override suspend fun stderrTail(): String {
        if (tailCalls++ == 0) firstTailGate?.await()
        if (failCleanup) throw java.io.IOException("tail unreadable")
        return stderr
    }

    override fun close() {
        closes++
        incoming.close()
        stuckWrite?.completeExceptionally(java.io.IOException("broken pipe"))
        if (failCleanup) throw java.io.IOException("kill failed")
    }
}

private class BlockedReadChannel : CodexChannel {
    private val unblocked = CompletableDeferred<Unit>()
    var closes = 0

    override suspend fun readLine(): String? = withContext(NonCancellable) { unblocked.await(); null }
    override suspend fun writeLine(line: String) {}
    override suspend fun stderrTail() = ""
    override fun close() { closes++; unblocked.complete(Unit) }
}

private class ScriptedHandler : CodexRequestHandler {
    val commands = mutableListOf<CommandApprovalRequest>()
    var onCommand: suspend (CommandApprovalRequest) -> ApprovalDecision = { ApprovalDecision.Accept }
    var onFileChange: suspend (FileChangeApprovalRequest) -> ApprovalDecision = { ApprovalDecision.Decline }
    override suspend fun commandApproval(request: CommandApprovalRequest): ApprovalDecision { commands += request; return onCommand(request) }
    override suspend fun fileChangeApproval(request: FileChangeApprovalRequest) = onFileChange(request)
    override suspend fun mcpElicitation(request: McpElicitationRequest) = request.serverName == "accepted"
}

private class Rig(scope: TestScope, val handler: ScriptedHandler = ScriptedHandler(), timeoutMillis: Long = 30_000, maxHandlers: Int = 64, maxNotifications: Int = 10_000) {
    val pipe = PipeChannel()
    val connection = CodexConnection(pipe, handler, scope.backgroundScope, timeoutMillis, maxHandlers, maxNotifications)
}

private suspend fun Test.ExecutionScope.virtual(block: suspend TestScope.() -> Unit) = with(testScope) { block() }

private fun delta(text: String) = """{"method":"item/agentMessage/delta","params":{"threadId":"t","turnId":"u","itemId":"i","delta":"$text"}}"""

val CodexConnectionTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("initialize sends the request, then initialized, and returns the server's version") { virtual {
        val rig = Rig(this)
        val response = async { rig.connection.initialize(CodexClientInfo("kinuvo", "1.0")) }
        runCurrent()
        val request = rig.pipe.nextWritten()
        assertEquals("""{"id":1,"method":"initialize","params":{"clientInfo":{"name":"kinuvo","version":"1.0"},"capabilities":{"experimentalApi":true,"requestAttestation":false}}}""", request.toString())
        rig.pipe.emit("""{"id":1,"result":{"userAgent":"kinuvo/0.178.0 (x)","codexHome":"/h","extra":1}}""")
        assertEquals(CodexVersion(0, 178, 0), response.await().version)
        assertEquals("""{"method":"initialized","params":{}}""", rig.pipe.written.receive())
    } }

    test("responses are matched to requests by id, in any order, and a string id never matches") { virtual {
        val rig = Rig(this)
        val first = async { rig.connection.request("a") }
        val second = async { rig.connection.request("b") }
        runCurrent()
        rig.pipe.written.receive()
        rig.pipe.written.receive()
        rig.pipe.emit("""{"id":"2","result":{"who":"impostor"}}""")
        rig.pipe.emit("""{"id":2,"result":{"who":"second"}}""")
        rig.pipe.emit("""{"id":1,"result":{"who":"first"}}""")
        assertEquals("""{"who":"first"}""", first.await().toString())
        assertEquals("""{"who":"second"}""", second.await().toString())
    } }

    test("an error response fails only its request") { virtual {
        val rig = Rig(this)
        val failing = async { runCatching { rig.connection.request("a") } }
        val fine = async { rig.connection.request("b") }
        runCurrent()
        rig.pipe.emit("""{"id":1,"error":{"code":-32000,"message":"refused"}}""")
        rig.pipe.emit("""{"id":2,"result":{}}""")
        assertEquals("refused", failing.await().exceptionOrNull()?.message)
        assertEquals(0, fine.await().let { (it as JsonObject).size })
    } }

    test("a request that gets no response times out in virtual time, and its late response is ignored") { virtual {
        val rig = Rig(this, timeoutMillis = 1_000)
        val request = async { runCatching { rig.connection.request("slow") } }
        runCurrent()
        advanceTimeBy(1_001)
        assertIs<CodexTimeoutException>(request.await().exceptionOrNull())
        rig.pipe.emit("""{"id":1,"result":{}}""")
        val next = async { rig.connection.request("next") }
        runCurrent()
        rig.pipe.emit("""{"id":2,"result":{"ok":true}}""")
        assertEquals("""{"ok":true}""", next.await().toString())
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    test("a server request may reuse the id of a pending client request, and concurrent ones are answered independently") { virtual {
        val gate = CompletableDeferred<ApprovalDecision>()
        val handler = ScriptedHandler().apply { onCommand = { gate.await() } }
        val rig = Rig(this, handler)
        val own = async { rig.connection.request("thread/start") }
        runCurrent()
        rig.pipe.written.receive()
        rig.pipe.emit(COMMAND_APPROVAL.replace("\"id\":0", "\"id\":1"))
        rig.pipe.emit(FILE_APPROVAL)
        runCurrent()
        assertEquals("""{"id":"p-7","result":{"decision":"decline"}}""", rig.pipe.written.receive())
        gate.complete(ApprovalDecision.Cancel)
        assertEquals("""{"id":1,"result":{"decision":"cancel"}}""", rig.pipe.written.receive())
        rig.pipe.emit("""{"id":1,"result":{"thread":true}}""")
        assertEquals("""{"thread":true}""", own.await().toString())
    } }

    test("unknown and legacy requests get a method-not-found error and notifications are ignored") { virtual {
        val rig = Rig(this)
        rig.pipe.emit("""{"id":5,"method":"execCommandApproval","params":{"callId":"c"}}""")
        rig.pipe.emit("""{"id":"x","method":"who/knows"}""")
        rig.pipe.emit("""{"id":6,"method":"mcpServer/elicitation/request","params":{"serverName":"ws","threadId":"t","turnId":"u","mode":"form","message":"m","requestedSchema":{"type":"object","properties":{}}}}""")
        rig.pipe.emit("""{"method":"codex/event/task_started","params":{}}""")
        rig.pipe.emit(delta("kept"))
        runCurrent()
        assertEquals("""{"id":5,"error":{"code":-32601,"message":"Unsupported request 'execCommandApproval'"}}""", rig.pipe.written.receive())
        assertEquals("""{"id":"x","error":{"code":-32601,"message":"Unsupported request 'who/knows'"}}""", rig.pipe.written.receive())
        assertEquals(0, rig.handler.commands.size)
        rig.pipe.eof()
        assertEquals(listOf("kept"), rig.connection.notifications.toList().map { assertIs<CodexNotification.AgentMessageDelta>(it).value.delta })
    } }

    test("an MCP elicitation is accepted with an empty form or declined") { virtual {
        val rig = Rig(this)
        for ((i, server) in listOf("accepted", "other").withIndex())
            rig.pipe.emit("""{"id":$i,"method":"mcpServer/elicitation/request","params":{"serverName":"$server","threadId":"t","turnId":"u","mode":"form","message":"m","requestedSchema":{"type":"object","properties":{}}}}""")
        runCurrent()
        assertEquals("""{"id":0,"result":{"action":"accept","content":{}}}""", rig.pipe.written.receive())
        assertEquals("""{"id":1,"result":{"action":"decline"}}""", rig.pipe.written.receive())
    } }

    test("a handler that throws answers with an error, and serverRequest/resolved cancels a pending handler") { virtual {
        val handler = ScriptedHandler().apply { onCommand = { throw IllegalStateException("boom") }; onFileChange = { awaitCancellation() } }
        val rig = Rig(this, handler)
        rig.pipe.emit(COMMAND_APPROVAL)
        runCurrent()
        assertEquals("""{"id":0,"error":{"code":-32603,"message":"boom"}}""", rig.pipe.written.receive())
        rig.pipe.emit(FILE_APPROVAL)
        runCurrent()
        rig.pipe.emit("""{"method":"serverRequest/resolved","params":{"requestId":"p-7","threadId":"t1"}}""")
        runCurrent()
        assertTrue(rig.pipe.written.tryReceive().isFailure)
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    test("too many concurrent requests are a protocol failure") { virtual {
        val handler = ScriptedHandler().apply { onCommand = { awaitCancellation() } }
        val rig = Rig(this, handler, maxHandlers = 2)
        for (id in 1..3) rig.pipe.emit(COMMAND_APPROVAL.replace("\"id\":0", "\"id\":$id"))
        runCurrent()
        assertEquals(CodexLost.Reason.ProtocolFailure, rig.connection.lost.await().reason)
    } }

    test("end of output loses the connection once, fails pending requests and ends the stream, with the stderr tail") { virtual {
        val rig = Rig(this)
        rig.pipe.stderr = "fatal: boom"
        val request = async { runCatching { rig.connection.request("a") } }
        runCurrent()
        rig.pipe.emit(delta("x"))
        rig.pipe.eof()
        val lost = rig.connection.lost.await()
        assertEquals(CodexLost.Reason.Eof, lost.reason)
        assertEquals("fatal: boom", lost.stderrTail)
        assertEquals(lost, assertIs<CodexLostException>(request.await().exceptionOrNull()).lost)
        assertEquals(1, rig.connection.notifications.toList().size)
        assertFailsWith<CodexLostException> { rig.connection.request("late") }
        assertEquals(1, rig.pipe.closes)
    } }

    test("malformed output, an oversized line and an unreadable notification are protocol failures") { virtual {
        for (bad in listOf("nope", """{"method":"turn/completed","params":{"threadId":"t"}}""")) {
            val rig = Rig(this)
            rig.pipe.emit(bad)
            assertEquals(CodexLost.Reason.ProtocolFailure, rig.connection.lost.await().reason, bad)
        }
        val oversized = Rig(this)
        oversized.pipe.fail(CodexProtocolException("Line exceeds 1024 bytes"))
        assertTrue("1024" in oversized.connection.lost.await().detail)
    } }

    test("a failed write loses the connection and fails the request") { virtual {
        val rig = Rig(this)
        rig.pipe.failWrites = true
        val failure = assertFailsWith<CodexLostException> { rig.connection.request("a") }
        assertEquals(CodexLost.Reason.ProtocolFailure, failure.lost.reason)
    } }

    test("a notification buffer overflow is a protocol failure") { virtual {
        val rig = Rig(this, maxNotifications = 2)
        repeat(3) { rig.pipe.emit(delta("x")) }
        assertTrue("overflowed" in rig.connection.lost.await().detail)
    } }

    test("close is idempotent, stops the stream and closes the channel") { virtual {
        val rig = Rig(this)
        val streamed = async { rig.connection.notifications.toList() }
        runCurrent()
        rig.connection.close()
        rig.connection.close()
        assertEquals(emptyList(), streamed.await())
        assertEquals(CodexLost.Reason.Closed, rig.connection.lost.await().reason)
        assertEquals(1, rig.pipe.closes)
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
        assertEquals(CodexLost.Reason.Closed, rig.connection.lost.await().reason)
        assertEquals(1, rig.pipe.closes)
    } }

    test("a write stalled past the timeout loses the connection instead of hanging, and queued writes fail with it") { virtual {
        val rig = Rig(this, timeoutMillis = 1_000)
        rig.pipe.stuckWrite = CompletableDeferred()
        val stalled = async { runCatching { rig.connection.request("a") } }
        val queued = async { runCatching { rig.connection.request("b") } }
        runCurrent()
        advanceTimeBy(1_001)
        val lost = rig.connection.lost.await()
        assertEquals(CodexLost.Reason.ProtocolFailure, lost.reason)
        assertTrue("stalled" in lost.detail)
        assertEquals(lost, assertIs<CodexLostException>(stalled.await().exceptionOrNull()).lost)
        assertEquals(lost, assertIs<CodexLostException>(queued.await().exceptionOrNull()).lost)
        assertEquals(1, rig.pipe.closes)
    } }

    test("a caller's own timeout during a slow write passes through and leaves the connection alive") { virtual {
        val rig = Rig(this, timeoutMillis = 10_000)
        val stuck = CompletableDeferred<Unit>()
        rig.pipe.stuckWrite = stuck
        val bounded = async { withTimeoutOrNull(500) { rig.connection.request("a") } }
        val strict = async { runCatching { withTimeout(600) { rig.connection.request("b") } } }
        runCurrent()
        advanceTimeBy(601)
        assertNull(bounded.await())
        assertIs<TimeoutCancellationException>(strict.await().exceptionOrNull())
        assertTrue(!rig.connection.lost.isCompleted)
        stuck.complete(Unit)
        runCurrent()
        rig.pipe.written.receive()
        rig.pipe.written.receive()
        val next = async { rig.connection.request("c") }
        runCurrent()
        assertEquals(3L, rig.pipe.nextWritten()["id"].toString().toLong())
        rig.pipe.emit("""{"id":3,"result":{"ok":true}}""")
        assertEquals("""{"ok":true}""", next.await().toString())
    } }

    test("a channel whose close or stderr tail throws still ends the connection") { virtual {
        val rig = Rig(this)
        rig.pipe.failCleanup = true
        rig.connection.close()
        assertEquals(CodexLost.Reason.Closed, rig.connection.lost.await().reason)
        assertFailsWith<CodexLostException> { rig.connection.request("late") }
    } }

    test("cancelling the connection's scope loses it, so pending requests and waiters do not hang") { virtual {
        val outer = CoroutineScope(coroutineContext + Job())
        val pipe = PipeChannel()
        val connection = CodexConnection(pipe, ScriptedHandler(), outer)
        val request = async { runCatching { connection.request("a") } }
        runCurrent()
        outer.cancel()
        runCurrent()
        assertEquals(CodexLost.Reason.Closed, connection.lost.await().reason)
        assertIs<CodexLostException>(request.await().exceptionOrNull())
        assertEquals(1, pipe.closes)
    } }

    test("a file change approval that asks for a root is declined without asking, and one without is the handler's call") { virtual {
        val asked = mutableListOf<FileChangeApprovalRequest>()
        val rig = Rig(this, ScriptedHandler().apply { onFileChange = { asked += it; ApprovalDecision.Accept } })
        rig.pipe.emit(FILE_APPROVAL_WITH_ROOT)
        runCurrent()
        assertEquals("""{"id":"p-9","result":{"decision":"decline"}}""", rig.pipe.written.receive())
        rig.pipe.emit(FILE_APPROVAL)
        runCurrent()
        assertEquals("""{"id":"p-7","result":{"decision":"accept"}}""", rig.pipe.written.receive())
        assertEquals(listOf("i2"), asked.map { it.itemId })
    } }

    test("MCP status is read through every page, and a repeating cursor is refused") { virtual {
        val rig = Rig(this)
        val servers = async { rig.connection.listMcpServers("t1") }
        runCurrent()
        assertEquals("""{"threadId":"t1"}""", rig.pipe.nextWritten()["params"].toString())
        rig.pipe.emit("""{"id":1,"result":{"data":[{"name":"kinuvo","authStatus":"bearerToken","tools":{"probe":{}}}],"nextCursor":"c2"}}""")
        runCurrent()
        assertEquals("""{"threadId":"t1","cursor":"c2"}""", rig.pipe.nextWritten()["params"].toString())
        rig.pipe.emit("""{"id":2,"result":{"data":[{"name":"other"}]}}""")
        assertEquals(listOf("kinuvo", "other"), servers.await().map { it.name })

        val looping = async { runCatching { rig.connection.listMcpServers() } }
        runCurrent()
        rig.pipe.written.receive()
        rig.pipe.emit("""{"id":3,"result":{"data":[],"nextCursor":"c"}}""")
        runCurrent()
        rig.pipe.written.receive()
        rig.pipe.emit("""{"id":4,"result":{"data":[],"nextCursor":"c"}}""")
        assertIs<CodexProtocolException>(looping.await().exceptionOrNull())
    } }

    test("thread and turn calls encode their params and decode the effective settings") { virtual {
        val rig = Rig(this)
        val thread = async { rig.connection.startThread(ThreadStartParams(model = "m", cwd = "/work", approvalsReviewer = "user", sandbox = "danger-full-access")) }
        runCurrent()
        assertEquals("""{"model":"m","cwd":"/work","approvalsReviewer":"user","sandbox":"danger-full-access"}""", rig.pipe.nextWritten()["params"].toString())
        rig.pipe.emit("""{"id":1,"result":{"thread":{"id":"t1","ephemeral":false,"cwd":"/work","future":1},"model":"m","modelProvider":"openai","approvalPolicy":"on-request","sandbox":{"type":"dangerFullAccess"},"instructionSources":[]}}""")
        assertEquals("t1", thread.await().thread.id)

        val turn = async { rig.connection.startTurn(TurnStartParams("t1", listOf(CodexUserInput.text("hi")))) }
        runCurrent()
        assertEquals("""{"threadId":"t1","input":[{"type":"text","text":"hi","text_elements":[]}]}""", rig.pipe.nextWritten()["params"].toString())
        rig.pipe.emit("""{"id":2,"result":{"turn":{"id":"u1","status":"inProgress","items":[]}}}""")
        assertEquals("u1", turn.await().turn.id)

        val interrupt = launch { rig.connection.interruptTurn("t1", "u1") }
        runCurrent()
        assertEquals("""{"threadId":"t1","turnId":"u1"}""", rig.pipe.nextWritten()["params"].toString())
        rig.pipe.emit("""{"id":3,"result":{}}""")
        interrupt.join()
    } }

    test("an unreadable response to a typed call fails the call but not the connection") { virtual {
        val rig = Rig(this)
        val account = async { runCatching { rig.connection.startThread(ThreadStartParams()) } }
        runCurrent()
        rig.pipe.emit("""{"id":1,"result":{"thread":"nope"}}""")
        assertIs<CodexProtocolException>(account.await().exceptionOrNull())
        assertTrue(!rig.connection.lost.isCompleted)
    } }

    test("cancelling the owning scope ends a connection stuck in a blocking read") { virtual {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val channel = BlockedReadChannel()
        val connection = CodexConnection(channel, ScriptedHandler(), owner)
        val caller = async { runCatching { connection.request("a") } }
        runCurrent()
        owner.cancel()
        runCurrent()
        assertEquals(1, channel.closes)
        assertTrue(connection.lost.isCompleted)
        assertEquals(CodexLost.Reason.Closed, connection.lost.await().reason)
        assertIs<CodexLostException>(caller.await().exceptionOrNull())
    } }

    test("a scope cancelled before the read loop starts still closes the channel and completes lost") { virtual {
        val owner = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val channel = BlockedReadChannel()
        val connection = CodexConnection(channel, ScriptedHandler(), owner)
        owner.cancel()
        runCurrent()
        assertEquals(1, channel.closes)
        assertTrue(connection.lost.isCompleted)
        assertEquals(CodexLost.Reason.Closed, connection.lost.await().reason)
    } }
}
