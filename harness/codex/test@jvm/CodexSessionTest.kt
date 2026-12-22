@file:RealTime

package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessSink
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.protocol.agent.AgentId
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
import kotlinx.coroutines.future.await
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private const val DEADLINE_MILLIS = 60_000L

private class SessionRig(
    private val previous: String? = null,
    private val env: Map<String, String> = emptyMap(),
    stopTimeoutMillis: Long = 3_000,
    requestTimeoutMillis: Long = 30_000,
    seed: List<String> = emptyList(),
) {
    val dir: File = Files.createTempDirectory("codex-session").toFile()
    val journal = File(dir, "journal").apply { if (seed.isNotEmpty()) writeText(seed.joinToString("\n", postfix = "\n")) }
    val homes = File(dir, "homes")
    val owner = File(dir, "owner").apply { mkdirs() }.also { File(it, "auth.json").writeText("{}") }
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val events = MutableStateFlow<List<HarnessEvent>>(emptyList())
    val launches = mutableListOf<List<String>>()
    val environments = mutableListOf<Map<String, String>>()
    @Volatile var launchGate: CompletableDeferred<Unit>? = null
    @Volatile var launchFailure: IOException? = null
    @Volatile var referencedBeforePrompt: Boolean? = null
    @Volatile var process: Process? = null
    @Volatile var afterReference: (suspend () -> Unit)? = null
    private var referenced: String? = previous

    private val launcher = CodexLauncher { command, cwd, environment ->
        synchronized(launches) { launches += command; environments += environment }
        launchGate?.await()
        launchFailure?.let { throw it }
        val java = File(System.getProperty("java.home"), "bin/java").path
        processLauncher(Dispatchers.IO).start(
            listOf(java, "-cp", System.getProperty("java.class.path"), "kinuvo.harness.codex.FakeCodexAppServerKt", "session"),
            cwd, environment + env + mapOf("FAKE_JOURNAL" to journal.path),
        ).also { process = it }
    }
    private val factory = CodexExecutionFactory(
        Dispatchers.IO, homes, CodexSettings(ownerHome = { owner }), launcher,
        stopTimeoutMillis = stopTimeoutMillis, requestTimeoutMillis = requestTimeoutMillis,
    )
    private val sink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) {}
        override suspend fun commit(entries: List<SessionEntry>) {}
    }
    val binding = SessionBinding.of(
        SessionId("s"), sink, HarnessSink { event -> events.update { it + event } }, { _, _ -> }, scope,
        initial = ExecutionSnapshot(SessionId("s"), externalSessionId = previous),
        changed = { snapshot ->
            if (snapshot.externalSessionId != referenced) {
                referenced = snapshot.externalSessionId
                referencedBeforePrompt = journalLines().none { it.startsWith("prompt ") }
                afterReference?.invoke()
            }
        },
    )

    val home get() = File(homes, "s")

    suspend fun open(): ExecutionSession = factory.open(
        HarnessConnection("c", "Codex", ExecutionConnection.BuiltIn),
        AgentRegistration(AgentId("a"), "Agent", "c", cwd = dir.absolutePath),
        binding,
    )

    suspend fun send(session: ExecutionSession, prompt: String, run: String, instructions: String? = null) =
        session.submit(ExecutionInput(prompt, runId = RunId(run), instructions = instructions), SteeringSource.None)

    suspend fun until(condition: (List<HarnessEvent>) -> Boolean): List<HarnessEvent> = withTimeout(DEADLINE_MILLIS) { events.first(condition) }

    suspend fun ended(count: Int = 1) = until { it.count { event -> event is HarnessEvent.TurnTerminal } >= count }

    suspend fun journalHas(line: String) = withTimeout(DEADLINE_MILLIS) { while (!journalLines().any { it.startsWith(line) }) delay(10) }

    fun journalLines() = if (journal.exists()) journal.readLines() else emptyList()

    fun terminals() = events.value.filterIsInstance<HarnessEvent.TurnTerminal>()
    fun lost() = events.value.filterIsInstance<HarnessEvent.Lost>()
    fun outputs() = events.value.filterIsInstance<HarnessEvent.Output>().map { it.event }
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

val CodexSessionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a turn streams, commits and ends once; its thread is stored before the prompt and its home is private") {
        withSession { rig, session ->
            rig.send(session, "hello", "r1", instructions = "Be brief")
            rig.ended()
            assertEquals(RunEndOutcome.Completed, rig.terminals().single().outcome)
            assertEquals(RunId("r1"), rig.terminals().single().runId)
            assertEquals(listOf("start", "prompt hello"), rig.journalLines())
            assertEquals("thread-1", rig.binding.state.snapshot().externalSessionId)
            assertEquals(true, rig.referencedBeforePrompt)
            assertTrue(AgentEvent.TextMessageContent("thread-1:m1", "Hi ") in rig.outputs())
            assertEquals(listOf("Hi there"), rig.commits().filterIsInstance<SessionEntry.AssistantMessage>().map { it.text })
            assertEquals(listOf("Greeting"), rig.commits().filterIsInstance<SessionEntry.Reasoning>().map { it.text })
            assertEquals(14L, rig.terminals().single().usage?.let { it.inputTokens + it.outputTokens })
            assertEquals(rig.home.path, rig.environments.single()["CODEX_HOME"])
            assertEquals(setOf("auth.json", "config.toml"), rig.home.list()!!.toSet())
            assertEquals("codex", rig.launches.single().first())
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("every turn runs in a fresh process that resumes the stored thread, and the exit between turns is not a loss") {
        withSession { rig, session ->
            rig.send(session, "hello", "r1")
            rig.ended()
            rig.send(session, "hello again", "r2")
            rig.ended(2)
            assertEquals(2, rig.launches.size)
            assertEquals(listOf("start", "prompt hello", "resume thread-1", "prompt hello again"), rig.journalLines())
            assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Completed), rig.terminals().map { it.outcome })
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("a restarted generation resumes the stored thread and never starts another") {
        withSession(SessionRig(previous = "thread-1", seed = listOf("start"))) { rig, session ->
            rig.send(session, "hello", "r1")
            rig.ended()
            assertEquals(listOf("start", "resume thread-1", "prompt hello"), rig.journalLines())
            assertEquals("thread-1", rig.binding.state.snapshot().externalSessionId)
        }
    }

    test("a thread that cannot be resumed refuses the turn and keeps the stored id, without starting a new thread") {
        withSession(SessionRig(previous = "thread-9")) { rig, session ->
            val refused = assertFailsWith<ExecutionRejected> { rig.send(session, "hello", "r1") }
            assertTrue("no rollout found" in refused.message.orEmpty(), refused.message)
            assertEquals(listOf("resume thread-9"), rig.journalLines())
            assertEquals("thread-9", rig.binding.state.snapshot().externalSessionId)
            assertEquals(RunEndOutcome.Cancelled, rig.ended().filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome)
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("a command approval is declined, nothing runs, and the turn carries on") {
        withSession { rig, session ->
            rig.send(session, "command", "r1")
            rig.ended()
            assertEquals(listOf("start", "prompt command", "decision:decline"), rig.journalLines())
            assertEquals(RunEndOutcome.Completed, rig.terminals().single().outcome)
            val result = rig.commits().filterIsInstance<SessionEntry.ToolResult>().single()
            assertTrue(result.isError)
            assertEquals(listOf("harness_call_denied"), rig.commits().filterIsInstance<SessionEntry.Notice>().map { it.code })
            assertTrue(rig.binding.state.snapshot().pending.isEmpty())
        }
    }

    test("a refused decision set falls back to cancel, and a patch approval is declined") {
        withSession(SessionRig(env = mapOf("FAKE_DECISIONS" to """["accept","cancel"]"""))) { rig, session ->
            rig.send(session, "command", "r1")
            rig.ended()
            assertTrue("decision:cancel" in rig.journalLines())
        }
        withSession { rig, session ->
            rig.send(session, "patch", "r1")
            rig.ended()
            assertTrue("decision:decline" in rig.journalLines())
            assertEquals("apply_patch", rig.commits().filterIsInstance<SessionEntry.ToolCall>().single().name)
        }
    }

    test("a stop interrupts the turn, which ends cancelled once, and the next turn runs") {
        withSession { rig, session ->
            rig.send(session, "slow", "r1")
            rig.until { it.filterIsInstance<HarnessEvent.Output>().any { output -> output.event is AgentEvent.TextMessageContent } }
            session.cancel()
            session.cancel()
            rig.ended()
            assertEquals(RunEndOutcome.Cancelled, rig.terminals().single().outcome)
            assertEquals(1, rig.journalLines().count { it == "interrupt" })
            assertEquals(1, rig.commits().filterIsInstance<SessionEntry.Notice>().count { it.code == "interrupted" })
            rig.send(session, "hello", "r2")
            rig.ended(2)
            assertEquals(RunEndOutcome.Completed, rig.terminals().last().outcome)
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("a turn Codex never ends after a stop is lost once, with no terminal") {
        withSession(SessionRig(stopTimeoutMillis = 300)) { rig, session ->
            rig.send(session, "stubborn", "r1")
            rig.until { it.filterIsInstance<HarnessEvent.Output>().any { output -> output.event is AgentEvent.TextMessageContent } }
            session.cancel()
            rig.until { it.any { event -> event is HarnessEvent.Lost } }
            session.close()
            assertEquals(1, rig.lost().size)
            assertTrue(rig.terminals().isEmpty())
            assertFailsWith<ExecutionRejected> { rig.send(session, "hello", "r2") }
        }
    }

    test("a stop that races the start cancels the turn before it is requested, and the turn is never sent") {
        withSession { rig, session ->
            val gate = CompletableDeferred<Unit>().also { rig.launchGate = it }
            val submitted = async(Dispatchers.Default) { rig.send(session, "hello", "r1") }
            withTimeout(DEADLINE_MILLIS) { while (synchronized(rig.launches) { rig.launches.isEmpty() }) delay(10) }
            session.cancel()
            gate.complete(Unit)
            submitted.await()
            val terminal = rig.ended().filterIsInstance<HarnessEvent.TurnTerminal>().single()
            assertEquals(RunEndOutcome.Cancelled, terminal.outcome)
            assertTrue(rig.journalLines().none { it.startsWith("prompt ") })
            rig.launchGate = null
            rig.send(session, "hello", "r2")
            rig.ended(2)
            assertEquals(RunEndOutcome.Completed, rig.terminals().last().outcome)
            assertEquals(1, rig.terminals().count { it.runId == RunId("r1") })
        }
    }

    test("a stop during a preparation that outlasts the stop deadline still cancels the turn, and turn/start is never sent") {
        withSession(SessionRig(stopTimeoutMillis = 200)) { rig, session ->
            val gate = CompletableDeferred<Unit>().also { rig.launchGate = it }
            val submitted = async(Dispatchers.Default) { rig.send(session, "hello", "r1") }
            withTimeout(DEADLINE_MILLIS) { while (synchronized(rig.launches) { rig.launches.isEmpty() }) delay(10) }
            session.cancel()
            delay(1_000)
            assertTrue(rig.lost().isEmpty())
            gate.complete(Unit)
            submitted.await()
            assertEquals(RunEndOutcome.Cancelled, rig.ended().filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome)
            assertTrue(rig.journalLines().none { it.startsWith("prompt ") })
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("a Session closed while its process is launching refuses the turn and never sends turn/start") {
        withSession { rig, session ->
            val gate = CompletableDeferred<Unit>().also { rig.launchGate = it }
            val submitted = async(Dispatchers.Default) { runCatching { rig.send(session, "hello", "r1") } }
            withTimeout(DEADLINE_MILLIS) { while (synchronized(rig.launches) { rig.launches.isEmpty() }) delay(10) }
            session.close()
            gate.complete(Unit)
            assertTrue(submitted.await().isFailure)
            assertTrue(rig.journalLines().none { it.startsWith("prompt ") })
        }
    }

    test("a Session closed after its turn is prepared refuses it as lost and never sends turn/start") {
        withSession { rig, session ->
            var closing: Job? = null
            rig.afterReference = {
                closing = rig.scope.launch { session.close() }
                rig.process?.onExit()?.let { exited -> withTimeout(DEADLINE_MILLIS) { exited.await() } }
            }
            val refused = assertFailsWith<ExecutionRejected> { rig.send(session, "hello", "r1") }
            closing?.join()
            assertEquals("The Codex connection was lost", refused.message)
            assertEquals(listOf("start"), rig.journalLines())
        }
    }

    test("an ambiguous turn/start is never resent: the connection is lost and the Session refuses more work") {
        withSession(SessionRig(requestTimeoutMillis = 500)) { rig, session ->
            val failure = assertFailsWith<IllegalStateException> { rig.send(session, "silent", "r1") }
            assertTrue(failure !is ExecutionRejected)
            rig.until { it.any { event -> event is HarnessEvent.Lost } }
            assertEquals(1, rig.journalLines().count { it.startsWith("prompt ") })
            assertTrue(rig.terminals().isEmpty())
            assertFailsWith<ExecutionRejected> { rig.send(session, "hello", "r2") }
            assertEquals(1, rig.journalLines().count { it.startsWith("prompt ") })
            assertEquals(1, rig.lost().size)
        }
    }

    test("a turn Codex refuses is cancelled, not lost, its error redacted, and the next turn runs") {
        withSession { rig, session ->
            val refused = assertFailsWith<ExecutionRejected> { rig.send(session, "refuse", "r1") }
            assertTrue("sk-abcdefgh12345678" !in refused.message.orEmpty() && "refused" in refused.message.orEmpty())
            assertEquals(RunEndOutcome.Cancelled, rig.ended().filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome)
            rig.send(session, "hello", "r2")
            rig.ended(2)
            assertEquals(RunEndOutcome.Completed, rig.terminals().last().outcome)
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("a process that cannot start fails the turn cleanly, and a later turn works") {
        withSession { rig, session ->
            rig.launchFailure = IOException("no such file")
            val refused = assertFailsWith<ExecutionRejected> { rig.send(session, "hello", "r1") }
            assertTrue("could not be started" in refused.message.orEmpty())
            assertEquals(RunEndOutcome.Cancelled, rig.ended().filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome)
            assertTrue(rig.lost().isEmpty())
            rig.launchFailure = null
            rig.send(session, "hello", "r2")
            rig.ended(2)
            assertEquals(RunEndOutcome.Completed, rig.terminals().last().outcome)
        }
    }

    test("a process that dies before the thread is open, an unsupported version and a missing sign-in refuse the turn without a thread") {
        for ((variable, expected) in listOf("FAKE_DIE_EARLY" to "stopped answering", "FAKE_VERSION" to "not a supported version", "FAKE_SIGNED_OUT" to "not signed in")) {
            withSession(SessionRig(env = mapOf(variable to "0.179.0"))) { rig, session ->
                val refused = assertFailsWith<ExecutionRejected> { rig.send(session, "hello", "r1") }
                assertTrue(expected in refused.message.orEmpty(), refused.message)
                rig.ended()
                assertEquals(RunEndOutcome.Cancelled, rig.terminals().single().outcome)
                assertTrue(rig.journalLines().none { it == "start" || it.startsWith("prompt ") })
                assertEquals(null, rig.binding.state.snapshot().externalSessionId)
                assertTrue(rig.lost().isEmpty())
            }
        }
    }

    test("a process that dies mid-turn is lost once and ends nothing") {
        withSession { rig, session ->
            rig.send(session, "crash", "r1")
            rig.until { it.any { event -> event is HarnessEvent.Lost } }
            session.close()
            assertEquals(1, rig.lost().size)
            assertTrue(rig.terminals().isEmpty())
        }
    }

    test("a replayed item and a repeated turn end still give one commit and one terminal") {
        withSession { rig, session ->
            rig.send(session, "replay", "r1")
            rig.ended()
            session.close()
            assertEquals(listOf("Once"), rig.commits().filterIsInstance<SessionEntry.AssistantMessage>().map { it.text })
            assertEquals(1, rig.terminals().size)
            assertTrue(rig.lost().isEmpty())
        }
    }

    test("a tool that is not enabled is a compatibility violation: lost once, no terminal") {
        withSession { rig, session ->
            rig.send(session, "tool", "r1")
            rig.until { it.any { event -> event is HarnessEvent.Lost } }
            assertTrue(rig.terminals().isEmpty())
            assertEquals(1, rig.lost().size)
        }
    }

    test("a failed turn reports a redacted failure") {
        withSession { rig, session ->
            rig.send(session, "fail", "r1")
            rig.ended()
            val outcome = assertIs<RunEndOutcome.Failed>(rig.terminals().single().outcome)
            assertTrue("Quota" in outcome.message && "sk-abcdefgh12345678" !in outcome.message)
        }
    }

    test("a second turn while one runs and unsupported input are refused") {
        withSession { rig, session ->
            rig.send(session, "slow", "r1")
            assertFailsWith<ExecutionRejected> { rig.send(session, "hello", "r2") }
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput("x", runId = RunId("r3"), options = mapOf("a" to "b")), SteeringSource.None) }
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput(" ", runId = RunId("r4")), SteeringSource.None) }
            assertFailsWith<ExecutionRejected> { session.submit(ExecutionInput("x"), SteeringSource.None) }
            session.cancel()
            rig.ended()
        }
    }

    test("closing is idempotent, stops a running turn's process and reports nothing for it") {
        withSession { rig, session ->
            rig.send(session, "slow", "r1")
            session.close()
            session.close()
            assertTrue(rig.terminals().isEmpty())
            assertFailsWith<ExecutionRejected> { rig.send(session, "hello", "r2") }
            assertFalse(rig.lost().size > 1)
        }
    }
}
