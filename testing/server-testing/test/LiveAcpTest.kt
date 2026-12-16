package kinuvo.testing.server

import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import kinuvo.client.KinuvoClient
import kinuvo.harness.acp.AcpExecutionFactory
import kinuvo.harness.HarnessPolicy
import kinuvo.server.execution.serverToolAgent
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.capability.CapabilitiesParams
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.HarnessOptionCategory
import kinuvo.protocol.session.*
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.awaitCondition
import kinuvo.testing.harness.awaitValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kinuvo.testing.onlyIfEnv
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * Real `claude-agent-acp` and `codex-acp` through the Server. Opt-in only: runs with `KINUVO_LIVE_ACP=1` and the adapter
 * on PATH, signed in; otherwise every case is disabled at discovery. Never run in CI. See docs/local-testing.md.
 */
private class LiveHarness(val id: String, val name: String, val binary: String) {
    val connection = HarnessConnection(id, name, ExecutionConnection.Acp(listOf(binary)))
    val onPath by lazy { AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).locate(binary) != null }
}

private val liveHarnesses = listOf(LiveHarness("claude-code", "Claude Code", "claude-agent-acp"), LiveHarness("codex", "Codex", "codex-acp"))

/** A Server and its one client. */
private class Live(val server: TestServer, val client: KinuvoClient, val agent: AgentId) : AutoCloseable {
    suspend fun history(session: SessionId) = client.call(SessionOperations.History, HistoryParams(agent, session, Int.MAX_VALUE, 1_000)).map { it.entry }

    suspend fun turn(session: SessionId, text: String, count: Int = 1): SessionEntry.RunEnded {
        client.call(ChatOperations.Send, SendParams(agent, session, text))
        return awaitValue("the run to end", 3.minutes) { history(session).filterIsInstance<SessionEntry.RunEnded>().getOrNull(count - 1) }
    }

    override fun close() = server.close()
}

val LiveAcpTest by testSuite(testConfig = TestConfig.onlyIfEnv("KINUVO_LIVE_ACP")) {
    for (harness in liveHarnesses) testSuite(harness.id, testConfig = if (harness.onPath) TestConfig else TestConfig.disable()) {
        val agent = AgentId("live-${harness.id}")

        /** Starts a Server on [home] with the adapter installed and [agent] registered on it, as each start forgets them. */
        suspend fun start(home: Path, workspace: String): Live {
            val server = TestServer.start(home = home, executionFactory = { runtime -> AcpExecutionFactory(runtime.sources, policy = { registration, session, kind, call ->
                runtime.composer.decideHarnessCall(registration.serverToolAgent(), session, kind, call)
            }) })
            try {
                return withContext(Dispatchers.Default) {
                    val client = server.client().also { it.connect() }
                    client.call(ExecutionOperations.SaveConnection, harness.connection)
                    client.call(ExecutionOperations.SaveAgent, AgentRegistration(agent, harness.name, harness.id, cwd = workspace))
                    Live(server, client, agent)
                }
            } catch (e: Throwable) { server.close(); throw e }
        }

        suspend fun live(body: suspend (Live, SessionId, suspend () -> Live) -> Unit) = TemporaryDirectories().use { directories ->
            val home = Path(directories.create("kinuvo-live-acp").toString())
            val workspace = directories.create("kinuvo-live-workspace").toString()
            val live = start(home, workspace)
            val session = try {
                withContext(Dispatchers.Default) { live.client.call(SessionOperations.Create, AgentRef(agent)).id }
            } catch (e: Throwable) { live.close(); throw e }
            withContext(Dispatchers.Default) { body(live, session) { start(home, workspace) } }
        }

        test("discovers its options", testConfig = TestConfig.testScope(false)) {
            TemporaryDirectories().use { directories ->
                val options = assertNotNull(AcpExecutionFactory(Sources.system(), policy = HarnessPolicy.Ask).discover(harness.connection, directories.create("kinuvo-live-discover").toString()))
                println("LiveAcpTest ${harness.id} options: ${options.map { "${it.id}=${it.values.map { v -> v.id }}" }}")
                assertTrue(options.any { it.category == HarnessOptionCategory.MODE }, options.toString())
            }
        }

        test("answers a trivial prompt through the Server", testConfig = TestConfig.testScope(false)) {
            live { live, session, _ ->
                live.use {
                    assertEquals(RunEndOutcome.Completed, live.turn(session, "Reply with the word ok and nothing else.").outcome)
                    val reply = live.history(session).filterIsInstance<SessionEntry.AssistantMessage>().joinToString(" ") { it.text }
                    assertTrue("ok" in reply.lowercase(), reply)
                }
            }
        }

        test("cancels a run", testConfig = TestConfig.testScope(false)) {
            live { live, session, _ ->
                live.use {
                    val client = live.client
                    client.call(ChatOperations.Send, SendParams(agent, session, "Count slowly from 1 to 500, one number per line, without using tools."))
                    awaitCondition("the run to start", 2.minutes) { client.call(SessionOperations.Get, SessionParams(agent, session)).status == SessionStatus.Running }
                    client.call(ChatOperations.Stop, StopParams(session))
                    val ended = awaitValue("the run to end", 2.minutes) { live.history(session).filterIsInstance<SessionEntry.RunEnded>().firstOrNull() }
                    assertEquals(RunEndOutcome.Cancelled, ended.outcome)
                }
            }
        }

        test("resumes its native session after a restart", testConfig = TestConfig.testScope(false)) {
            live { live, session, restart ->
                live.use {
                    assertTrue(live.client.call(SessionOperations.Capabilities, CapabilitiesParams(agent, session)).execution?.resume == true, "${harness.id} doesn't advertise resume")
                    assertEquals(RunEndOutcome.Completed, live.turn(session, "Remember the word kiwi. Reply with ok.").outcome)
                }
                restart().use { again ->
                    again.client.call(ExecutionOperations.Resume, ExecutionRef(session.value))
                    assertEquals(RunEndOutcome.Completed, again.turn(session, "Which word did I ask you to remember? Reply with that word only.", count = 2).outcome)
                    val reply = again.history(session).filterIsInstance<SessionEntry.AssistantMessage>().last().text
                    assertTrue("kiwi" in reply.lowercase(), reply)
                }
            }
        }
    }
}
