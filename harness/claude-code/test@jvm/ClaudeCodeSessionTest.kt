@file:RealTime

package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HARNESS_STALLED
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessVerdict
import kinuvo.harness.HarnessSink
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.McpServerDescriptor
import kinuvo.harness.STALL_MILLIS
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.ToolCallId
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.testing.RealTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val DEADLINE_MILLIS = 60_000L

private val DenyAll = HarnessPolicy { _, _, _, _ -> HarnessVerdict.Deny("Not allowed") }
private val AllowAll = HarnessPolicy { _, _, _, _ -> HarnessVerdict.Allow }

private class SessionRig(
    previous: String? = null,
    private val env: Map<String, String> = emptyMap(),
    stopTimeoutMillis: Long = 3_000,
    policy: HarnessPolicy = DenyAll,
    stallMillis: Long = STALL_MILLIS,
) {
    val dir: File = Files.createTempDirectory("claude-session").toFile()
    val journal = File(dir, "journal")
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val events = MutableStateFlow<List<HarnessEvent>>(emptyList())
    val timeline = mutableListOf<String>()
    val launches = mutableListOf<List<String>>()
    val environments = mutableListOf<Map<String, String>>()
    val decided = mutableListOf<HarnessToolCall>()
    private var referenced: String? = previous
    @Volatile var hold: CompletableDeferred<Unit>? = null

    private val launcher = ClaudeCodeLauncher { command, cwd, environment ->
        launches += command
        environments += environment
        val resume = command.indexOf("--resume").takeIf { it >= 0 }?.let { command[it + 1] }.orEmpty()
        val java = File(System.getProperty("java.home"), "bin/java").path
        processLauncher(Dispatchers.IO).start(
            listOf(java, "-cp", System.getProperty("java.class.path"), "kinuvo.testing.claudecode.FakeClaudeCliKt"),
            cwd, environment + env + mapOf("FAKE_JOURNAL" to journal.path, "FAKE_RESUME" to resume),
        )
    }
    private val factory = ClaudeCodeExecutionFactory(Dispatchers.IO, { registration, session, kind, call -> decided += call; policy.decide(registration, session, kind, call) }, launcher = launcher, stopTimeoutMillis = stopTimeoutMillis, stallMillis = stallMillis)
    private val sink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) {}
        override suspend fun commit(entries: List<SessionEntry>) {}
    }
    val binding = SessionBinding.of(
        SessionId("s"), sink,
        HarnessSink { event ->
            if (event is HarnessEvent.Output && event.event is AgentEvent.ToolCallStart) hold?.await()
            synchronized(timeline) { timeline += event::class.simpleName.orEmpty() }; events.update { it + event } },
        { _, _ -> }, scope, initial = ExecutionSnapshot(SessionId("s"), externalSessionId = previous),
        changed = { snapshot -> if (snapshot.externalSessionId != referenced) { referenced = snapshot.externalSessionId; synchronized(timeline) { timeline += "reference:$referenced" } } },
    )

    suspend fun open(): ExecutionSession = factory.open(
        HarnessConnection("c", "Claude", ExecutionConnection.ClaudeCode()),
        AgentRegistration(AgentId("a"), "Agent", "c", cwd = dir.absolutePath),
        binding,
    )

    suspend fun send(session: ExecutionSession, prompt: String, run: String, instructions: String? = null, mcp: McpServerDescriptor? = null) =
        session.submit(ExecutionInput(prompt, runId = RunId(run), instructions = instructions, mcp = mcp), SteeringSource.None)

    suspend fun until(description: String, condition: (List<HarnessEvent>) -> Boolean): List<HarnessEvent> =
        withTimeout(DEADLINE_MILLIS) { events.first(condition) }

    suspend fun journalHas(line: String) = withTimeout(DEADLINE_MILLIS) { while (!journalLines().any { it.startsWith(line) }) delay(10) }

    suspend fun pending(count: Int): List<PendingInteraction> = withTimeout(DEADLINE_MILLIS) {
        while (binding.state.snapshot().pending.size != count) delay(10)
        binding.state.snapshot().pending
    }

    suspend fun reply(session: ExecutionSession, request: PendingInteraction, option: String?) =
        session.answer(request.id, InteractionAnswer.Harness(option?.let { Json.parseToJsonElement("""{"optionId":"$it"}""") } ?: JsonNull))

    fun executed() = journalLines().filter { it.startsWith("executed:") }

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

private class McpEndpointStub(private val record: suspend () -> Unit = {}, private val status: Int = 200) : AutoCloseable {
    val authorizations = mutableListOf<String?>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/mcp") { exchange ->
            synchronized(authorizations) { authorizations += exchange.requestHeaders.getFirst("Authorization") }
            exchange.requestBody.readBytes()
            if (status == 200) runBlocking { record() }
            val body = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"done"}],"isError":false}}""".toByteArray()
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        start()
    }
    val descriptor = McpServerDescriptor("http://127.0.0.1:${server.address.port}/mcp", "Bearer secret-token", setOf("probe"))
    override fun close() = server.stop(0)
}

val ClaudeCodeMcpSessionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("the Kinuvo MCP server is installed before the prompt, and cleared by a turn without one") {
        McpEndpointStub().use { stub ->
            withSession { rig, session ->
                rig.send(session, "say-hello", "r1", mcp = stub.descriptor)
                rig.until("first terminal") { rig.terminals().size == 1 }
                rig.send(session, "say-second", "r2")
                rig.until("second terminal") { rig.terminals().size == 2 }
                val lines = rig.journalLines().filter { it.startsWith("mcp-set:") || it.startsWith("input:") }
                assertEquals(listOf("mcp-set:kinuvo", "input:say-hello", "mcp-set:", "input:say-second"), lines)
                assertFalse(rig.launches.flatten().any { "secret-token" in it })
            }
        }
    }

    test("a Kinuvo MCP call reaches the endpoint with its credential and needs neither a policy decision nor an approval") {
        val rig = SessionRig(policy = DenyAll)
        McpEndpointStub(record = { rig.binding.state.boundSink(delegated = true).publish(AgentEvent.ToolCallStart(ToolCallId("e1"), "probe", "{}")) }).use { stub ->
            withSession(rig) { rig, session ->
                rig.send(session, "call mcp__kinuvo__probe t1 {\"a\":1}", "r1", mcp = stub.descriptor)
                rig.until("terminal") { rig.terminals().isNotEmpty() }
                assertEquals(listOf("hook:allow", "mcp:t1:ok"), rig.journalLines().filter { it.startsWith("hook:") || it.startsWith("mcp:") })
                assertEquals<List<String?>>(listOf("Bearer secret-token"), stub.authorizations)
                assertTrue(rig.decided.isEmpty() && rig.binding.state.snapshot().pending.isEmpty())
                assertTrue(rig.journalLines().none { "secret-token" in it })
                assertTrue(rig.commits().none { it is SessionEntry.ToolCall || it is SessionEntry.ToolResult || it is SessionEntry.Notice })
                assertTrue(rig.events.value.filterIsInstance<HarnessEvent.Output>().none { it.event is AgentEvent.ToolCallStart || it.event is AgentEvent.ToolCallResult })
            }
        }
    }

    test("a delegated call whose request never reaches the endpoint is reported before the turn ends") {
        McpEndpointStub(status = 401).use { stub ->
            withSession(SessionRig(policy = DenyAll)) { rig, session ->
                rig.send(session, "call mcp__kinuvo__probe t1 {}", "r1", mcp = stub.descriptor)
                rig.until("terminal") { rig.terminals().isNotEmpty() }
                assertEquals(listOf("hook:allow", "mcp:t1:error"), rig.journalLines().filter { it.startsWith("hook:") || it.startsWith("mcp:") })
                assertTrue(rig.commits().none { it is SessionEntry.ToolCall || it is SessionEntry.ToolResult })
                val notices = rig.commits().filterIsInstance<SessionEntry.Notice>()
                assertEquals(listOf("harness_call_failed"), notices.map { it.code })
                val order = rig.events.value.mapNotNull { event -> if (event is HarnessEvent.TurnTerminal) "terminal" else if (event is HarnessEvent.Commit && event.entries.any { it is SessionEntry.Notice }) "notice" else null }
                assertEquals(listOf("notice", "terminal"), order)
            }
        }
    }

    val bashThenProbe = "call Bash t1 {\"command\":\"ls\"}\ncall mcp__kinuvo__probe t2 {}"
    fun SessionRig.endpoint() = McpEndpointStub(record = { binding.state.boundSink(delegated = true).publish(AgentEvent.ToolCallStart(ToolCallId("e1"), "probe", "{}")) })

    test("a failed Kinuvo call is reported next to a native tool call in the same turn") {
        McpEndpointStub(status = 401).use { stub ->
            withSession(SessionRig(policy = AllowAll)) { rig, session ->
                rig.send(session, bashThenProbe, "r1", mcp = stub.descriptor)
                rig.until("terminal") { rig.terminals().isNotEmpty() }
                assertEquals(listOf("executed:Bash:t1"), rig.executed())
                assertEquals(listOf("harness_call_failed"), rig.commits().filterIsInstance<SessionEntry.Notice>().map { it.code })
            }
        }
    }

    test("a delivered Kinuvo call next to a native tool call is not reported") {
        val rig = SessionRig(policy = AllowAll)
        rig.endpoint().use { stub ->
            withSession(rig) { rig, session ->
                rig.send(session, bashThenProbe, "r1", mcp = stub.descriptor)
                rig.until("terminal") { rig.terminals().isNotEmpty() }
                assertEquals(listOf("executed:Bash:t1"), rig.executed())
                assertTrue(rig.commits().none { it is SessionEntry.Notice })
            }
        }
    }

    test("a native tool start still queued when the turn ends does not report a delivered Kinuvo call") {
        val rig = SessionRig(policy = AllowAll)
        rig.endpoint().use { stub ->
            withSession(rig) { rig, session ->
                val hold = CompletableDeferred<Unit>().also { rig.hold = it }
                coroutineScope {
                    val sent = async { rig.send(session, bashThenProbe, "r1", mcp = stub.descriptor) }
                    rig.journalHas("executed:Bash:t1")
                    rig.journalHas("mcp:t2:ok")
                    hold.complete(Unit)
                    sent.await()
                }
                rig.until("terminal") { rig.terminals().isNotEmpty() }
                assertTrue(rig.commits().none { it is SessionEntry.Notice })
            }
        }
    }

    val refused = listOf(
        "a tool outside the descriptor" to ("call mcp__kinuvo__other t1 {}" to emptyMap()),
        "another server" to ("call mcp__other__probe t1 {}" to emptyMap()),
        "a call without provenance" to ("call mcp__kinuvo__probe t1 {}" to mapOf("FAKE_MCP_PROVENANCE" to "none")),
        "a call from a configured source" to ("call mcp__kinuvo__probe t1 {}" to mapOf("FAKE_MCP_PROVENANCE" to "foreign")),
    )
    for ((name, case) in refused) test("$name is refused") {
        McpEndpointStub().use { stub ->
            withSession(SessionRig(env = case.second, policy = DenyAll)) { rig, session ->
                rig.send(session, case.first, "r1", mcp = stub.descriptor)
                rig.until("terminal") { rig.terminals().isNotEmpty() }
                assertEquals(listOf("hook:deny"), rig.journalLines().filter { it.startsWith("hook:") })
                assertTrue(stub.authorizations.isEmpty() && rig.journalLines().none { it.startsWith("mcp:") })
                assertEquals(1, rig.commits().count { it is SessionEntry.ToolCall })
            }
        }
    }

    test("a call is not delegated when the run has no Kinuvo MCP server") {
        withSession(SessionRig(policy = DenyAll)) { rig, session ->
            rig.send(session, "call mcp__kinuvo__probe t1 {}", "r1")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertEquals(listOf("hook:deny"), rig.journalLines().filter { it.startsWith("hook:") })
        }
    }

    for (failure in listOf("set-error", "set-errors", "status-error", "status-wrong")) test("$failure rejects the submit before any prompt") {
        McpEndpointStub().use { stub ->
            withSession(SessionRig(env = mapOf("FAKE_MCP" to failure))) { rig, session ->
                assertFailsWith<ExecutionRejected> { rig.send(session, "say-hello", "r1", mcp = stub.descriptor) }
                assertTrue(rig.journalLines().none { it.startsWith("input:") })
                if (failure != "set-error") rig.until("lost") { rig.lost().size == 1 } else rig.until("terminal") { rig.terminals().isNotEmpty() }
                assertEquals(if (failure == "set-error") listOf(RunEndOutcome.Cancelled) else emptyList(), rig.terminals().map { it.outcome })
                assertEquals(if (failure == "set-error") 0 else 1, rig.lost().size)
            }
        }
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
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertEquals(RunEndOutcome.Cancelled, rig.terminals().single().outcome)
        }
    }

    test("a turn that shows nothing is stopped with a notice, and the next one runs") {
        withSession(SessionRig(stallMillis = 1_000)) { rig, session ->
            val submit = async { runCatching { rig.send(session, "stay-silent", "r1") } }
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            submit.await()
            assertEquals(RunEndOutcome.Cancelled, rig.terminals().single().outcome)
            assertEquals(1, rig.events.value.filterIsInstance<HarnessEvent.Commit>().flatMap { it.entries }.count { it is SessionEntry.Notice && it.code == HARNESS_STALLED })
            rig.send(session, "say-hello", "r2")
            rig.until("second terminal") { rig.terminals().size == 2 }
            assertEquals(RunEndOutcome.Completed, rig.terminals().last().outcome)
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

    test("the process is launched with the restricted profile and environment") {
        withSession { rig, _ ->
            assertEquals(ClaudeCodeLaunchOptions().argv(), rig.launches.single())
            assertEquals(ClaudeCodeEnvironment, rig.environments.single().filterKeys { it in ClaudeCodeEnvironment })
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

    test("the factory declares its proven gates and the capabilities it can honor") {
        val factory = ClaudeCodeExecutionFactory(Dispatchers.IO, DenyAll)
        val gates = factory.gates(HarnessConnection("c", "C", ExecutionConnection.ClaudeCode()))
        assertTrue(gates.toolIdentity && gates.unproven.isEmpty())
        assertEquals(HarnessGate.Disabled, gates.categories[HarnessToolCategory.Other])
        withSession { _, session ->
            assertTrue(session.capabilities.resume && session.capabilities.cancel && session.capabilities.approvals)
            assertFalse(session.capabilities.questions || session.capabilities.mcp)
            assertTrue(session.acceptsMcp)
        }
    }

    test("an Allow verdict lets the tool execute once, and the policy saw the native call") {
        withSession(SessionRig(policy = { _, _, _, _ -> HarnessVerdict.Allow })) { rig, session ->
            rig.send(session, "call Read t1 {\"file_path\":\"/work/a.txt\"}", "r1")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertEquals(listOf("attempt:Read:t1", "hook:allow", "executed:Read:t1"), rig.journalLines().filter { it.startsWith("attempt") || it.startsWith("hook") || it.startsWith("executed") })
            assertEquals("tool:claude-code/default/Read", rig.decided.single().native!!.identity.key)
            assertEquals("/work/a.txt", rig.decided.single().native!!.path)
        }
    }

    test("a Deny verdict executes nothing, raises nothing and shows a notice") {
        withSession { rig, session ->
            rig.send(session, "call Bash t1 {\"command\":\"rm -rf x\"}", "r1")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertTrue(rig.executed().isEmpty())
            assertEquals(listOf("hook:deny", "denied:Bash:t1"), rig.journalLines().filter { it.startsWith("hook") || it.startsWith("denied") })
            assertTrue(rig.binding.state.snapshot().pending.isEmpty())
            assertEquals("harness_call_denied", rig.commits().filterIsInstance<SessionEntry.Notice>().single().code)
        }
    }

    test("an Ask verdict raises one approval; allow once executes once with no updatedPermissions") {
        withSession(SessionRig(policy = { _, _, _, _ -> HarnessVerdict.Ask })) { rig, session ->
            rig.send(session, "call Bash t1 {\"command\":\"echo hi\"}", "r1")
            val request = rig.pending(1).single()
            assertIs<PendingInteraction.HarnessApproval>(request)
            assertTrue(rig.executed().isEmpty())
            rig.reply(session, request, "allow-once")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertEquals(listOf("executed:Bash:t1"), rig.executed())
            assertTrue("permission:allow" in rig.journalLines())
            assertTrue(rig.journalLines().none { "updatedPermissions" in it })
            assertTrue(rig.binding.state.snapshot().pending.isEmpty())
        }
    }

    for (option in listOf("deny", null)) test("an Ask answered with ${option ?: "a skip"} executes nothing") {
        withSession(SessionRig(policy = { _, _, _, _ -> HarnessVerdict.Ask })) { rig, session ->
            rig.send(session, "call Write t1 {\"file_path\":\"/a\",\"content\":\"c\"}", "r1")
            rig.reply(session, rig.pending(1).single(), option)
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertTrue(rig.executed().isEmpty())
            assertTrue("permission:deny" in rig.journalLines())
        }
    }

    for (mode in listOf("change-input", "change-id")) test("a can_use_tool that differs from the hook's call ($mode) executes nothing and asks nothing") {
        withSession(SessionRig(env = mapOf("FAKE_MODE" to mode), policy = { _, _, _, _ -> HarnessVerdict.Ask })) { rig, session ->
            rig.send(session, "call Bash t1 {\"command\":\"echo hi\"}", "r1")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertTrue(rig.executed().isEmpty())
            assertTrue("permission:deny" in rig.journalLines())
            assertTrue(rig.binding.state.snapshot().pending.isEmpty())
        }
    }

    test("two parallel asks are answered independently") {
        withSession(SessionRig(policy = { _, _, _, _ -> HarnessVerdict.Ask })) { rig, session ->
            rig.send(session, "call Read ta {\"file_path\":\"/a\"}\ncall Read tb {\"file_path\":\"/b\"}", "r1")
            val requests = rig.pending(2)
            rig.reply(session, requests[0], "deny")
            rig.pending(1)
            rig.reply(session, rig.binding.state.snapshot().pending.single(), "allow-once")
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertEquals(1, rig.executed().size)
        }
    }

    test("a Stop during a pending ask clears it, executes nothing, ends cancelled, and the next turn works") {
        withSession(SessionRig(policy = { _, _, _, _ -> HarnessVerdict.Ask })) { rig, session ->
            rig.send(session, "call Bash t1 {\"command\":\"echo hi\"}", "r1")
            val request = rig.pending(1).single()
            session.cancel()
            rig.until("terminal") { rig.terminals().isNotEmpty() }
            assertTrue(rig.binding.state.snapshot().pending.isEmpty())
            assertTrue(rig.executed().isEmpty())
            assertEquals(RunEndOutcome.Cancelled, rig.terminals().single().outcome)
            assertEquals(false, session.respond(request.id, InteractionAnswer.Harness(Json.parseToJsonElement("""{"optionId":"allow-once"}"""))))
            rig.send(session, "say-second", "r2")
            rig.until("second terminal") { rig.terminals().size == 2 }
            assertEquals(RunEndOutcome.Completed, rig.terminals()[1].outcome)
            assertTrue(rig.executed().isEmpty())
        }
    }

    test("closing the session with an ask pending clears it and executes nothing") {
        withSession(SessionRig(policy = { _, _, _, _ -> HarnessVerdict.Ask })) { rig, session ->
            rig.send(session, "call Bash t1 {\"command\":\"echo hi\"}", "r1")
            rig.pending(1)
            session.close()
            assertTrue(rig.binding.state.snapshot().pending.isEmpty())
            assertTrue(rig.executed().isEmpty())
        }
    }

    for (listing in listOf("managed", "extra")) test("a hooks listing with $listing hooks refuses the open and leaves nothing running") {
        val rig = SessionRig(env = mapOf("FAKE_LISTING" to listing))
        try {
            withTimeout(DEADLINE_MILLIS) { assertFailsWith<ClaudeCodeInitializeRefused> { rig.open() } }
            assertTrue(rig.events.value.isEmpty())
            assertTrue(rig.journalLines().none { it.startsWith("input:") })
        } finally {
            rig.finish(null)
        }
    }

    for (settings in listOf("env", "user-source", "ineligible")) test("settings that are not the reviewed managed ones ($settings) refuse the open and leave nothing running") {
        val rig = SessionRig(env = mapOf("FAKE_SETTINGS" to settings))
        try {
            withTimeout(DEADLINE_MILLIS) { assertFailsWith<ClaudeCodeInitializeRefused> { rig.open() } }
            assertTrue(rig.events.value.isEmpty())
            assertTrue(rig.journalLines().none { it.startsWith("input:") })
        } finally {
            rig.finish(null)
        }
    }

    for (settings in listOf("env-after-open", "error-after-open")) test("a pre-prompt settings check that fails ($settings) rejects the submit, loses the generation and sends nothing") {
        withSession(SessionRig(env = mapOf("FAKE_SETTINGS" to settings))) { rig, session ->
            assertFailsWith<ExecutionRejected> { rig.send(session, "say-hello", "r1") }
            rig.until("lost") { rig.lost().size == 1 }
            assertTrue(rig.terminals().isEmpty())
            assertTrue(rig.journalLines().none { it.startsWith("input:") })
        }
    }

    for (listing in listOf("extra-after-open", "error-after-open")) test("a pre-prompt hooks check that fails ($listing) rejects the submit, loses the generation and sends nothing") {
        withSession(SessionRig(env = mapOf("FAKE_LISTING" to listing))) { rig, session ->
            assertFailsWith<ExecutionRejected> { rig.send(session, "say-hello", "r1") }
            rig.until("lost") { rig.lost().size == 1 }
            assertTrue(rig.terminals().isEmpty())
            assertTrue(rig.journalLines().none { it.startsWith("input:") })
            assertFailsWith<ExecutionRejected> { rig.send(session, "say-second", "r2") }
        }
    }
}
