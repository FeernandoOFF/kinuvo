package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.acp.AcpExecutionFactory
import kinuvo.protocol.Api
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.capability.CapabilitiesParams
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.HarnessOptionCategory
import kinuvo.protocol.session.*
import kinuvo.server.execution.MemoryExecutionRecovery
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.awaitCondition
import kinuvo.testing.harness.awaitValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Real `claude-agent-acp` and `codex-acp` through the Server. Opt-in only: runs with `KINUVO_LIVE_ACP=1` and the adapter
 * on PATH, signed in; otherwise every case is disabled at discovery. Never run in CI. See docs/local-testing.md.
 */
private val liveAcp = System.getenv("KINUVO_LIVE_ACP") == "1"

private class LiveHarness(val id: String, val name: String, val binary: String) {
    val connection = HarnessConnection(id, name, ExecutionConnection.Acp(listOf(binary)))
    val available by lazy { liveAcp && AcpExecutionFactory().locate(binary) != null }
}

private val liveHarnesses = listOf(LiveHarness("claude-code", "Claude Code", "claude-agent-acp"), LiveHarness("codex", "Codex", "codex-acp"))

private suspend fun LiveHarness.server(home: Path, recovery: MemoryExecutionRecovery) =
    TestServer.start(home = home, recovery = recovery, executionFactory = { AcpExecutionFactory() })

private suspend fun TestServer.history(agent: AgentId, session: SessionId) =
    client().also { it.connect() }.call(Api.History, HistoryParams(agent, session, 500)).map { it.entry }

val LiveAcpTest by testSuite(testConfig = if (liveAcp) TestConfig else TestConfig.disable()) {
    if (!liveAcp) println("LiveAcpTest skipped: set KINUVO_LIVE_ACP=1 to run real ACP adapters")
    for (harness in liveHarnesses) testSuite(harness.id, testConfig = if (harness.available) TestConfig else TestConfig.disable()) {
        if (liveAcp && !harness.available) println("LiveAcpTest ${harness.id} skipped: ${harness.binary} is not on PATH")
        val agent = AgentId("live-${harness.id}")

        /** Starts a Server on [home] with the adapter installed and [agent] registered on it, as each start forgets them. */
        suspend fun start(home: Path, recovery: MemoryExecutionRecovery, workspace: String): TestServer {
            val server = harness.server(home, recovery)
            try {
                withContext(Dispatchers.Default) {
                    val client = server.client().also { it.connect() }
                    client.call(Api.SaveHarnessConnection, harness.connection)
                    client.call(Api.RegisterExternalAgent, AgentRegistration(agent, harness.name, harness.id, cwd = workspace))
                }
            } catch (e: Throwable) { server.close(); throw e }
            return server
        }

        suspend fun live(body: suspend (TestServer, SessionId, suspend () -> TestServer) -> Unit) = TemporaryDirectories().use { directories ->
            val home = Path(directories.create("kinuvo-live-acp").toString())
            val workspace = directories.create("kinuvo-live-workspace").toString()
            val recovery = MemoryExecutionRecovery()
            val server = start(home, recovery, workspace)
            val session = try {
                withContext(Dispatchers.Default) { server.client().also { it.connect() }.call(Api.CreateSession, AgentRef(agent)).id }
            } catch (e: Throwable) { server.close(); throw e }
            withContext(Dispatchers.Default) { body(server, session) { start(home, recovery, workspace) } }
        }

        suspend fun TestServer.turn(session: SessionId, text: String, count: Int = 1): SessionEntry.RunEnded {
            client().also { it.connect() }.call(Api.Send, SendParams(agent, session, text))
            return awaitValue("the run to end", 3.minutes) { history(agent, session).filterIsInstance<SessionEntry.RunEnded>().getOrNull(count - 1) }
        }

        test("discovers its options", testConfig = TestConfig.testScope(false)) {
            TemporaryDirectories().use { directories ->
                val options = assertNotNull(AcpExecutionFactory().discover(harness.connection, directories.create("kinuvo-live-discover").toString()))
                println("LiveAcpTest ${harness.id} options: ${options.map { "${it.id}=${it.values.map { v -> v.id }}" }}")
                assertTrue(options.any { it.category == HarnessOptionCategory.MODE }, options.toString())
            }
        }

        test("answers a trivial prompt through the Server", testConfig = TestConfig.testScope(false)) {
            live { server, session, _ ->
                server.use {
                    assertEquals(RunEndOutcome.Completed, server.turn(session, "Reply with the word ok and nothing else.").outcome)
                    val reply = server.history(agent, session).filterIsInstance<SessionEntry.AssistantMessage>().joinToString(" ") { it.text }
                    assertTrue("ok" in reply.lowercase(), reply)
                }
            }
        }

        test("cancels a run", testConfig = TestConfig.testScope(false)) {
            live { server, session, _ ->
                server.use {
                    val client = server.client().also { it.connect() }
                    client.call(Api.Send, SendParams(agent, session, "Count slowly from 1 to 500, one number per line, without using tools."))
                    awaitCondition("the run to start", 2.minutes) { client.call(Api.Session, SessionParams(agent, session)).status == SessionStatus.Running }
                    client.call(Api.Stop, StopParams(session))
                    val ended = awaitValue("the run to end", 2.minutes) { server.history(agent, session).filterIsInstance<SessionEntry.RunEnded>().firstOrNull() }
                    assertEquals(RunEndOutcome.Cancelled, ended.outcome)
                }
            }
        }

        test("resumes its native session after a restart", testConfig = TestConfig.testScope(false)) {
            live { server, session, restart ->
                val resumable = server.use {
                    val supported = server.client().also { it.connect() }.call(Api.Capabilities, CapabilitiesParams(agent, session)).execution?.resume == true
                    if (supported) assertEquals(RunEndOutcome.Completed, server.turn(session, "Remember the word kiwi. Reply with ok.").outcome)
                    supported
                }
                if (!resumable) { println("LiveAcpTest ${harness.id}: resume not advertised, skipped"); return@live }
                restart().use { again ->
                    withContext(Dispatchers.Default) {
                        again.client().also { it.connect() }.call(Api.ResumeExecution, ExecutionRef(session.value))
                        assertEquals(RunEndOutcome.Completed, again.turn(session, "Which word did I ask you to remember? Reply with that word only.", count = 2).outcome)
                        val reply = again.history(agent, session).filterIsInstance<SessionEntry.AssistantMessage>().last().text
                        assertTrue("kiwi" in reply.lowercase(), reply)
                    }
                }
            }
        }
    }
}
