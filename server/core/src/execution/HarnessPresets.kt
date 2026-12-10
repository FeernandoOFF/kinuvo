package kinuvo.server.execution

import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.HarnessConfigOption
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.HarnessOptionCategory
import kinuvo.server.Tolerance

/**
 * A coding-agent harness the Server offers to add in one tap: the ACP adapter's npm [pkg] and the [binary] it installs.
 * [riskModes] maps a Risk tolerance to the harness mode that enforces about the same; tolerances it lacks have none.
 */
internal class PresetSpec(val id: String, val name: String, val pkg: String, val binary: String, val signInHint: String, val riskModes: Map<Tolerance, String>) {
    val command get() = listOf(binary)
    val installArgs get() = listOf("install", "-g", pkg)
    val installCommand get() = "npm install -g $pkg"
    fun connection() = HarnessConnection(id, name, ExecutionConnection.Acp(command))

    /** The mode for [tolerance], else the closest stricter one, among [offered] values; null when none is (the harness asks). */
    fun riskMode(tolerance: Tolerance, offered: Collection<String>): String? =
        Tolerance.entries.filter { it <= tolerance }.asReversed().firstNotNullOfOrNull { t -> riskModes[t]?.takeIf { it in offered } }
}

internal val HarnessPresetSpecs = listOf(
    PresetSpec("claude-code", "Claude Code", "@agentclientprotocol/claude-agent-acp", "claude-agent-acp", "Run `claude` and sign in",
        mapOf(Tolerance.Default to "default", Tolerance.Relaxed to "acceptEdits", Tolerance.Full to "bypassPermissions")),
    PresetSpec("codex", "Codex", "@zed-industries/codex-acp", "codex-acp", "Run `codex login`",
        mapOf(Tolerance.Default to "read-only", Tolerance.Relaxed to "workspace-write", Tolerance.Full to "agent-full-access")),
)

/** The preset whose adapter [connection] runs, by its command's binary name. */
internal fun presetFor(connection: HarnessConnection): PresetSpec? {
    val binary = (connection.connection as? ExecutionConnection.Acp)?.command?.firstOrNull()?.substringAfterLast('/')?.substringAfterLast('\\')?.removeSuffix(".cmd") ?: return null
    return HarnessPresetSpecs.firstOrNull { it.binary == binary }
}

/** The mode value [connection]'s harness should start in for [tolerance], from its [options]; null means let the harness ask. */
internal fun riskOption(connection: HarnessConnection, options: List<HarnessConfigOption>, tolerance: Tolerance): String? {
    val mode = options.firstOrNull { it.category == HarnessOptionCategory.MODE } ?: return null
    return presetFor(connection)?.riskMode(tolerance, mode.values.map { it.id })
}
