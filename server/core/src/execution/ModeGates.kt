package kinuvo.server.execution

import kinuvo.protocol.execution.HarnessConfigOption
import kinuvo.protocol.execution.HarnessOptionCategory
import kinuvo.harness.HarnessGates

/** A mode must preserve every gate even under Full; bypass and unknown modes never qualify. */
internal fun modeAllowed(value: String, gates: HarnessGates): Boolean =
    value !in setOf("bypassPermissions", "agent-full-access") && gates.unproven.isEmpty()

internal fun clampModes(options: List<HarnessConfigOption>, chosen: Map<String, String>, gates: (String) -> HarnessGates): Map<String, String> {
    val modes = options.filter { it.category == HarnessOptionCategory.MODE }.map { it.id }.toSet()
    return chosen.filter { (id, value) -> id !in modes || modeAllowed(value, gates(value)) }
}
