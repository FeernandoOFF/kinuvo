package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.approval.DenyRules
import kinuvo.server.tools.ToolScope
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val PolicyAdmissionTest by testSuite {
    testFixture { TestHome() } asContextForEach {
        test("every omitted or unproven category refuses every tolerance") {
            for (tolerance in Tolerance.entries) for (category in HarnessToolCategory.entries) {
                val gates = HarnessGates.BuiltIn.copy(categories = HarnessGates.BuiltIn.categories - category)
                assertNotNull(Policy(agent, trustRules, tolerance).admission(gates))
            }
        }
        test("gated and verified disabled categories admit Strict") {
            assertNull(Policy(agent, trustRules, Tolerance.Strict).admission(HarnessGates.BuiltIn))
            val disabled = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
            assertNull(Policy(agent, trustRules, scope = ToolScope.only("web_search")).admission(disabled, true))
        }
        test("anonymous calls refuse identity Deny rules and mandatory asks") {
            val gates = HarnessGates.BuiltIn.copy(toolIdentity = false)
            trustRules.update(agent.id) { rules -> rules.copy(deny = DenyRules(tools = listOf("deploy"))) }
            assertNotNull(Policy(agent, trustRules).admission(gates))
            assertNull(Policy(agent, trustRules).admission(HarnessGates.BuiltIn))
            trustRules.update(agent.id) { rules -> rules.copy(deny = DenyRules()) }
            assertNotNull(Policy(agent, trustRules).admission(gates, true))
            assertNotNull(Policy(agent, trustRules, scope = ToolScope.All.child(ToolScope(ask = setOf("deploy")))).admission(gates))
        }
        test("anonymous calls refuse narrowed scopes including inherited ones") {
            val gates = HarnessGates.BuiltIn.copy(toolIdentity = false)
            assertNotNull(Policy(agent, trustRules, scope = ToolScope.All.child(ToolScope.only("deploy"))).admission(gates))
            assertNull(Policy(agent, trustRules, scope = ToolScope(ceiling = Tolerance.Strict)).admission(gates))
        }
        test("identity-capable gates admit enforceable restrictions and missing categories still refuse") {
            trustRules.update(agent.id) { rules -> rules.copy(deny = DenyRules(tools = listOf("deploy"))) }
            val ask = ToolScope.All.child(ToolScope(names = setOf("deploy"), ask = setOf("deploy")))
            assertNull(Policy(agent, trustRules, scope = ask).admission(HarnessGates.BuiltIn, true))
            assertNotNull(Policy(agent, trustRules, scope = ask).admission(HarnessGates.BuiltIn.copy(toolIdentity = false), true))
            val missing = HarnessGates.BuiltIn.copy(categories = HarnessGates.BuiltIn.categories - HarnessToolCategory.Mcp)
            assertNotNull(Policy(agent, trustRules, scope = ask).admission(missing, true))
        }
    }
}
