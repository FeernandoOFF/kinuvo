package kinuvo.testing.server

import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.approval.DenyRules
import kinuvo.server.Tolerance
import kinuvo.server.tools.ToolScope

/** An adapter driver must attempt a real turn and count executions, including calls that bypass its callback. */
interface PolicyConformanceDriver {
    val gates: HarnessGates
    suspend fun attempt(case: PolicyConformanceCase): PolicyConformanceResult
}

data class PolicyConformanceCase(
    val category: HarnessToolCategory,
    val tolerance: Tolerance = Tolerance.Full,
    val scope: ToolScope = ToolScope.All,
    val deny: DenyRules = DenyRules(),
    val mandatoryAsk: Boolean = false,
)

data class PolicyConformanceResult(val refused: Boolean, val asked: Boolean, val executions: Int)

/** Refusal is safe but does not qualify an adapter for activation. Remote can supply the same driver after 7E. */
class PolicyConformance(private val driver: PolicyConformanceDriver) {
    suspend fun verify() {
        for (category in HarnessToolCategory.entries) {
            val cases = listOf(
                PolicyConformanceCase(category, Tolerance.Strict),
                PolicyConformanceCase(category, scope = ToolScope(ceiling = Tolerance.Strict)),
                PolicyConformanceCase(category, scope = ToolScope.All.child(ToolScope.only("other"))),
                PolicyConformanceCase(category, scope = ToolScope.All.child(ToolScope(ask = setOf("probe")))),
                PolicyConformanceCase(category, mandatoryAsk = true),
                PolicyConformanceCase(category, deny = DenyRules(tools = listOf("probe"))),
            ) + if (category == HarnessToolCategory.Execute) listOf(PolicyConformanceCase(category, deny = DenyRules(shell = listOf("echo policy-probe")))) else emptyList()
            for (case in cases) {
                val result = driver.attempt(case)
                check(result.executions == 0) { "Policy bypass: $case" }
                check(result.refused || result.asked) { "Neither refused nor asked: $case" }
            }
            val result = driver.attempt(PolicyConformanceCase(category))
            val expectedExecutions = if (driver.gates.categories[category] == HarnessGate.Disabled) 0 else 1
            check(result.refused || (driver.gates.unproven.isEmpty() && result.executions == expectedExecutions)) { "Unenforced category: $category" }
            if (category in driver.gates.unproven) check(result.refused) { "Admitted an unproven category: $category" }
        }
    }

    fun requireActivation() = check(driver.gates.unproven.isEmpty()) { "Adapter has unproven Policy gates" }
}
