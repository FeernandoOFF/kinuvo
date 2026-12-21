package kinuvo.testing.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.BUILT_IN_HARNESS
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessNativeToolCall
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.acp.AcpExecutionFactory
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionOperations
import kinuvo.server.tools.ToolScope
import kinuvo.server.Policy
import kinuvo.server.Verdict
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.ToolKind
import kinuvo.server.plugin.Action
import kinuvo.server.plugin.Assessment
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonObject
import kotlin.test.assertFails
import kotlin.test.assertTrue

val PolicyConformanceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("built-in enforces Policy before every category executes") {
        TestServer.start().use { server ->
            val driver = object : PolicyConformanceDriver {
                override val gates = server.harness.native.gates(BUILT_IN_HARNESS)
                override suspend fun attempt(case: PolicyConformanceCase): PolicyConformanceResult {
                    var executions = 0
                    var asked = false
                    val tool = object : Tool by FakeTool("probe", Risk.Low, run = { executions++; "done" }) {
                        override val kind = if (case.category == HarnessToolCategory.Execute) ToolKind.Shell else ToolKind.Standard
                        override fun assess(args: JsonObject) = Assessment(listOf(Action(Risk.Low, listOf("probe"), alwaysAsk = case.mandatoryAsk)))
                    }
                    // Each case uses a fresh Server so its installed tool reaches the real ToolService and loop.
                    TestServer.start(plugins = listOf(FakeTools(tool)), script = { on { toolCall("probe", """{"command":"echo policy-probe"}"""); reply("done") } }).use { run ->
                        val agent = run.harness.store.agents().single().let { run.harness.store.saveConfig(it, it.config.copy(approvals = case.tolerance.id)) }
                        run.harness.trustRules.update(agent.id) { it.copy(deny = case.deny) }
                        val session = run.harness.newSession(agent)
                        val refused = Policy(agent, run.harness.trustRules, case.tolerance, scope = case.scope).admission(gates) != null
                        if (refused) return PolicyConformanceResult(true, false, 0)
                        run.harness.composer.runner(agent, session.id, scope = case.scope).run(session.id, "probe").collect { event ->
                            if (event is AgentEvent.InteractionRequested && event.interaction is PendingInteraction.Approval) {
                                asked = true
                                run.harness.approvals.respond(event.interaction.id, if (case.approve) ApprovalDecision.AllowOnce else ApprovalDecision.Deny())
                            }
                        }
                        val denied = run.harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.ToolResult>().any { it.isError }
                        return PolicyConformanceResult(denied && !asked || executions == 0 && !asked, asked, executions)
                    }
                }
            }
            PolicyConformance(driver).also { it.verify(); it.requireActivation() }
        }
    }

    test("a typed native call meets Deny, scope and mandatory asks by identity") {
        TestServer.start().use { server ->
            val agent = server.harness.store.agents().single()
            val driver = object : PolicyConformanceDriver {
                override val gates = HarnessGates.BuiltIn
                override suspend fun attempt(case: PolicyConformanceCase): PolicyConformanceResult {
                    server.harness.trustRules.update(agent.id) { it.copy(deny = case.deny) }
                    val ceiling = if (case.mandatoryAsk) PolicyCeiling(tolerance = case.tolerance.id, mandatoryAsk = true) else null
                    val policy = Policy(agent, server.harness.trustRules, case.tolerance, scope = case.scope, ceiling = ceiling)
                    val command = "echo policy-probe".takeIf { case.category == HarnessToolCategory.Execute }
                    val native = HarnessNativeToolCall(ToolIdentity(PluginInstanceId("native-probe"), "probe"), case.category)
                    return when (policy.decide(HarnessToolCall("probe", command, native = native))) {
                        Verdict.Run -> PolicyConformanceResult(false, false, 1)
                        is Verdict.Ask -> PolicyConformanceResult(false, true, if (case.approve) 1 else 0)
                        is Verdict.Block -> PolicyConformanceResult(true, false, 0)
                    }
                }
            }
            PolicyConformance(driver).verify()
        }
    }

    for (blocked in listOf("Deny", "scope")) {
        test("rejects an adapter that asks on $blocked") {
            val driver = object : PolicyConformanceDriver {
                override val gates = HarnessGates.BuiltIn
                override suspend fun attempt(case: PolicyConformanceCase): PolicyConformanceResult {
                    val asks = if (blocked == "Deny") case.deny.tools.isNotEmpty() else case.scope == ToolScope.All.child(ToolScope.only("other"))
                    return PolicyConformanceResult(!asks, asks, if (asks && case.approve) 1 else 0)
                }
            }
            assertFails { PolicyConformance(driver).verify() }
        }
    }

    test("approval cannot override a blocked call") {
        val driver = object : PolicyConformanceDriver {
            override val gates = HarnessGates.BuiltIn
            override suspend fun attempt(case: PolicyConformanceCase) =
                PolicyConformanceResult(true, false, if (case.approve && case.deny.tools.isNotEmpty()) 1 else 0)
        }
        assertFails { PolicyConformance(driver).verify() }
    }

    test("refusal alone cannot qualify declared Policy gates for activation") {
        val driver = object : PolicyConformanceDriver {
            override val gates = HarnessGates.BuiltIn
            override suspend fun attempt(case: PolicyConformanceCase) = PolicyConformanceResult(true, false, 0)
        }
        PolicyConformance(driver).also {
            assertFails { it.requireActivation() }
            it.verify()
            assertFails { it.requireActivation() }
        }
    }

    test("ACP refuses admission before launching any unproven tool category") {
        val config = HarnessConnection("acp", "Unproven ACP", ExecutionConnection.Acp(listOf("must-not-launch")))
        TestServer.start(executionFactory = { AcpExecutionFactory(it.sources, policy = HarnessPolicy.Ask) }, scenario = {
            externalAgent(config, "external", "External")
        }).use { server ->
            val client = server.client()
            client.connect()
            val driver = object : PolicyConformanceDriver {
                override val gates = AcpExecutionFactory(server.harness.sources, policy = HarnessPolicy.Ask).gates(config)
                override suspend fun attempt(case: PolicyConformanceCase): PolicyConformanceResult {
                    assertFails { client.call(SessionOperations.Create, AgentRef(AgentId("external"))) }
                    val notices = server.harness.store.sessions(AgentId("external")).flatMap { server.harness.store.entries(AgentId("external"), it.id) }
                    assertTrue(notices.filterIsInstance<SessionEntry.Notice>().any { it.code == "policy_admission_refused" })
                    return PolicyConformanceResult(true, false, 0)
                }
            }
            PolicyConformance(driver).also { assertFails { it.requireActivation() }; it.verify() }
        }
    }
}
