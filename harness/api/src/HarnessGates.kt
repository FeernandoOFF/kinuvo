package kinuvo.harness

/** Categories cover native tools, connected tools, and future tools not known to the adapter. */
enum class HarnessToolCategory { Read, Edit, Execute, Network, Mcp, Other }

enum class HarnessGate { Policy, Disabled, Unproven }

/** Disabled means the adapter has applied and verified its own configuration before executing a turn. */
data class HarnessGates(
    val categories: Map<HarnessToolCategory, HarnessGate> = emptyMap(),
    val toolIdentity: Boolean = false,
) {
    val unproven: Set<HarnessToolCategory> get() = HarnessToolCategory.entries.filterTo(mutableSetOf()) {
        categories[it] == null || categories[it] == HarnessGate.Unproven
    }
    val hasTools: Boolean get() = categories.values.any { it != HarnessGate.Disabled }

    companion object {
        val Unproven = HarnessGates()
        val BuiltIn = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Policy }, toolIdentity = true)
    }
}
