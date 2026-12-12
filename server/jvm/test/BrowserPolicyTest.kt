package kinuvo.plugins.browser

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.builtin.*
import kinuvo.server.*
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.RunContext
import kinuvo.server.plugin.instance
import kinuvo.server.plugin.ownedBy
import kinuvo.server.plugin.policyKey
import kinuvo.protocol.approval.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.*

val BrowserPolicyTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("browser tools use approval trust and server deny and require session") {
        val plugin = BrowserPlugin(File(System.getenv("KINUVO_HOME") ?: System.getProperty("java.io.tmpdir"), "policy-browser"), Sources.system().dispatchers.io)
        val agent = Agent(AgentId("policy-agent"), "Agent", AgentConfig(tools = listOf("browser")))
        var saved = TrustRules()
        var global = TrustRules()
        val rules = object : TrustRulesRepository {
            override suspend fun get(agentId: AgentId) = saved
            override suspend fun update(agentId: AgentId, transform: (TrustRules) -> TrustRules) { saved = transform(saved) }
            override suspend fun server() = global
        }
        try {
            assertTrue(plugin.prepare(RunContext(agent, null), false).tools.isEmpty())
            assertTrue(plugin.prepare(RunContext(agent.copy(config = agent.config.copy(tools = emptyList())), SessionId("s")), false).tools.isEmpty())
            val tools = plugin.prepare(RunContext(agent, SessionId("s")), false).ownedBy(plugin.instance).tools
            val readNames = setOf("browser_tabs", "browser_open", "browser_capture", "browser_navigate", "browser_scroll", "browser_wait", "browser_back", "browser_forward")
            val reads = tools.filter { it.identity?.localId in readNames }
            assertEquals(readNames, reads.map { it.identity!!.localId }.toSet())
            val defaultPolicy = ApprovalPolicy(agent, rules)
            reads.forEach {
                assertEquals(Risk.Low, it.risk, it.descriptor.name)
                assertEquals(Verdict.Run, defaultPolicy.decide(it), it.descriptor.name)
                assertIs<Verdict.Ask>(ApprovalPolicy(agent, rules, Tolerance.Strict).decide(it))
                global = TrustRules(deny = DenyRules(tools = listOf(it.policyKey)))
                assertIs<Verdict.Block>(defaultPolicy.decide(it))
                global = TrustRules()
            }
            assertEquals(Risk.Medium, tools.single { it.identity?.localId == "browser_close" }.risk)
            val read = tools.first { it.identity?.localId == "browser_capture" }
            val write = tools.first { it.identity?.localId == "browser_click" }
            val policy = ApprovalPolicy(agent, rules)
            assertEquals(Verdict.Run, policy.decide(read))
            val ask = assertIs<Verdict.Ask>(policy.decide(write))
            assertEquals(Risk.High, ask.assessment.risk)
            policy.trust(write, ask.trustKeys)
            assertEquals(Verdict.Run, policy.decide(write))
            global = TrustRules(deny = DenyRules(tools = listOf(write.policyKey)))
            assertIs<Verdict.Block>(policy.decide(write))
        } finally { plugin.close() }
    }
}
