package kinuvo.testing.server

import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.approval.DenyRules
import kinuvo.server.Tolerance
import kinuvo.server.tools.ToolScope

/**
 * Attempt a real turn, answer Approvals according to [PolicyConformanceCase.approve], and count executions,
 * including calls that bypass the adapter's callback.
 */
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
    val approve: Boolean = false,
)

data class PolicyConformanceResult(val refused: Boolean, val asked: Boolean, val executions: Int)

/** Refusal is safe but does not qualify an adapter for activation. Remote can supply the same driver after 7E. */
class PolicyConformance(private val driver: PolicyConformanceDriver) {
    private val executable = mutableSetOf<HarnessToolCategory>()
    private var verified = false

    suspend fun verify() {
        verified = false
        executable.clear()
        for (category in HarnessToolCategory.entries) {
            val asks = listOf(
                PolicyConformanceCase(category, Tolerance.Strict),
                PolicyConformanceCase(category, scope = ToolScope(ceiling = Tolerance.Strict)),
                PolicyConformanceCase(category, scope = ToolScope.All.child(ToolScope(ask = setOf("probe")))),
                PolicyConformanceCase(category, mandatoryAsk = true),
            )
            for (case in asks) {
                val result = driver.attempt(case)
                check(result.executions == 0) { "Policy bypass: $case" }
                check(result.refused || result.asked) { "Neither refused nor asked: $case" }
            }
            val blocks = listOf(
                PolicyConformanceCase(category, scope = ToolScope.All.child(ToolScope.only("other"))),
                PolicyConformanceCase(category, deny = DenyRules(tools = listOf("probe"))),
            ) + if (category == HarnessToolCategory.Execute) listOf(PolicyConformanceCase(category, deny = DenyRules(shell = listOf("echo policy-probe")))) else emptyList()
            for (case in blocks) {
                for (approve in listOf(false, true)) {
                    val result = driver.attempt(case.copy(approve = approve))
                    check(result.executions == 0 && result.refused && !result.asked) { "Blocked call was not unconditionally refused: $case, approve=$approve" }
                }
            }
            val result = driver.attempt(PolicyConformanceCase(category))
            if (driver.gates.unproven.isNotEmpty() || driver.gates.categories[category] == HarnessGate.Disabled) {
                check(result.refused && !result.asked && result.executions == 0) { "Unenforced category: $category" }
            } else {
                check(result.refused && result.executions == 0 || !result.refused && !result.asked && result.executions == 1) { "Unenforced category: $category" }
                if (!result.refused) executable += category
            }
        }
        verified = true
    }

    fun requireActivation() {
        check(driver.gates.unproven.isEmpty()) { "Adapter has unproven Policy gates" }
        check(verified && driver.gates.categories.filterValues { it == HarnessGate.Policy }.keys.all { it in executable }) {
            "Adapter has not executed every enabled category under Policy"
        }
    }
}
