package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessSink
import kinuvo.harness.SessionBinding
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionProbe
import kinuvo.protocol.execution.ExecutionReadiness
import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.execution.HarnessConfigOption
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class NamedFactory(val name: String, val deleted: MutableList<String> = mutableListOf()) : ExecutionFactory {
    override suspend fun sessionDeleted(sessionId: SessionId) { deleted += "$name:${sessionId.value}" }
    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(toolIdentity = name != "acp")
    override suspend fun probe(config: HarnessConnection) = ExecutionProbe(ExecutionReadiness(true, true), title = name)
    override suspend fun discover(config: HarnessConnection, cwd: String): List<HarnessConfigOption>? = emptyList<HarnessConfigOption>().takeIf { name != "acp" }
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession = throw IllegalStateException(name)
}

val LocalExecutionRouterTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a deleted Session is announced to every adapter, whichever connection it used") {
        val deleted = mutableListOf<String>()
        LocalExecutionRouter(NamedFactory("acp", deleted), NamedFactory("claude-code", deleted), NamedFactory("codex", deleted)).sessionDeleted(SessionId("s"))
        assertEquals(listOf("acp:s", "claude-code:s", "codex:s"), deleted)
    }

    test("each connection type reaches its own adapter for gates, probe, discover and open") {
        val router = LocalExecutionRouter(NamedFactory("acp"), NamedFactory("claude-code"), NamedFactory("codex"))
        val claude = HarnessConnection("c", "Claude Code", ExecutionConnection.ClaudeCode())
        val codex = HarnessConnection("x", "Codex", ExecutionConnection.Codex())
        val acp = HarnessConnection("a", "ACP", ExecutionConnection.Acp(listOf("agent")))
        assertEquals(true, router.gates(claude).toolIdentity)
        assertEquals(false, router.gates(acp).toolIdentity)
        assertEquals("claude-code", router.probe(claude).title)
        assertEquals("codex", router.probe(codex).title)
        assertEquals("acp", router.probe(acp).title)
        assertEquals(emptyList(), router.discover(claude, "/work"))
        assertEquals(emptyList(), router.discover(codex, "/work"))
        assertEquals(null, router.discover(acp, "/work"))
        val scope = CoroutineScope(SupervisorJob())
        try {
            val binding = SessionBinding.of(
                SessionId("s"),
                object : ExecutionSink {
                    override suspend fun publish(event: AgentEvent) {}
                    override suspend fun commit(entries: List<SessionEntry>) {}
                },
                HarnessSink { }, { _, _ -> }, scope, initial = ExecutionSnapshot(SessionId("s")),
            )
            assertEquals("claude-code", assertFailsWith<IllegalStateException> { router.open(claude, AgentRegistration(AgentId("a"), "A", "c", cwd = "/work"), binding) }.message)
            assertEquals("codex", assertFailsWith<IllegalStateException> { router.open(codex, AgentRegistration(AgentId("a"), "A", "x", cwd = "/work"), binding) }.message)
            assertEquals("acp", assertFailsWith<IllegalStateException> { router.open(acp, AgentRegistration(AgentId("a"), "A", "a", cwd = "/work"), binding) }.message)
        } finally { scope.cancel() }
    }
}
