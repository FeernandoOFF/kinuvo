package kinuvo.server.execution

import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.HarnessConfigOption
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.HarnessOptionCategory
import kinuvo.harness.HarnessGates

/** Install metadata only; permission modes come from the adapter's proven gates. */
internal class PresetSpec(val id: String, val name: String, val pkg: String, val binary: String, val signInHint: String) {
    val command get() = listOf(binary)
    val installArgs get() = listOf("install", "-g", pkg)
    val installCommand get() = "npm install -g $pkg"
    fun connection() = HarnessConnection(id, name, ExecutionConnection.Acp(command))
}

internal val HarnessPresetSpecs = listOf(
    PresetSpec("claude-code", "Claude Code", "@agentclientprotocol/claude-agent-acp", "claude-agent-acp", "Run `claude` and sign in"),
    PresetSpec("codex", "Codex", "@agentclientprotocol/codex-acp", "codex-acp", "Run `codex login`"),
)

/** The preset whose adapter [connection] runs: its binary (any folder, `.cmd` or `.exe`) or `npx [-y] <pkg>[@version]`. */
internal fun presetFor(connection: HarnessConnection): PresetSpec? {
    val command = (connection.connection as? ExecutionConnection.Acp)?.command ?: return null
    fun name(arg: String) = arg.substringAfterLast('/').substringAfterLast('\\').removeSuffix(".cmd").removeSuffix(".exe")
    val binary = command.firstOrNull()?.let(::name) ?: return null
    if (binary == "npx") {
        val pkg = command.drop(1).firstOrNull { !it.startsWith("-") } ?: return null
        return HarnessPresetSpecs.firstOrNull { pkg == it.pkg || pkg.startsWith(it.pkg + "@") }
    }
    return HarnessPresetSpecs.firstOrNull { it.binary == binary }
}

/** A mode must preserve every gate even under Full; bypass and unknown modes never qualify. */
internal fun modeAllowed(value: String, gates: HarnessGates): Boolean =
    value !in setOf("bypassPermissions", "agent-full-access") && gates.unproven.isEmpty()

internal fun clampModes(options: List<HarnessConfigOption>, chosen: Map<String, String>, gates: (String) -> HarnessGates): Map<String, String> {
    val modes = options.filter { it.category == HarnessOptionCategory.MODE }.map { it.id }.toSet()
    return chosen.filter { (id, value) -> id !in modes || modeAllowed(value, gates(value)) }
}
