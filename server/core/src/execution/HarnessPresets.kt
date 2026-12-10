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
internal class PresetSpec(val id: String, val name: String, val pkg: String, val binary: String, val signInHint: String, val riskModes: Map<Tolerance, String>, val defaultSafeModes: Set<String> = emptySet()) {
    val command get() = listOf(binary)
    val installArgs get() = listOf("install", "-g", pkg)
    val installCommand get() = "npm install -g $pkg"
    fun connection() = HarnessConnection(id, name, ExecutionConnection.Acp(command))

    /** The mode for [tolerance], else the closest stricter one, among [offered] values; null when none is (the harness asks). */
    fun riskMode(tolerance: Tolerance, offered: Collection<String>): String? =
        Tolerance.entries.filter { it <= tolerance }.asReversed().firstNotNullOfOrNull { t -> riskModes[t]?.takeIf { it in offered } }
}

/**
 * Mode ids from the adapters' sources. Claude Code (`session-mode.ts`): `default` asks before changes, `acceptEdits`
 * accepts file edits but still asks for commands, `bypassPermissions` asks for nothing; `plan` and `auto` change how it
 * works rather than what it may do, so they are not mapped. Codex (`AgentMode.ts`): `read-only` asks to edit or reach
 * the network, `workspace-write` edits the workspace, `agent-full-access` asks for nothing; `agent` lets a reviewer
 * model approve, so it is not mapped. Neither has a mode that asks before reads, so Strict keeps the harness asking.
 * Claude's `plan` only plans and changes nothing, so it is no looser than Default.
 */
internal val HarnessPresetSpecs = listOf(
    PresetSpec("claude-code", "Claude Code", "@agentclientprotocol/claude-agent-acp", "claude-agent-acp", "Run `claude` and sign in",
        mapOf(Tolerance.Default to "default", Tolerance.Relaxed to "acceptEdits", Tolerance.Full to "bypassPermissions"), setOf("plan")),
    PresetSpec("codex", "Codex", "@agentclientprotocol/codex-acp", "codex-acp", "Run `codex login`",
        mapOf(Tolerance.Default to "read-only", Tolerance.Relaxed to "workspace-write", Tolerance.Full to "agent-full-access")),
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

/** The Risk tolerance a preset's mode [value] needs; null when unknown, e.g. a reviewer mode or a custom harness. */
internal fun modeTolerance(connection: HarnessConnection, value: String): Tolerance? = presetFor(connection)?.let { preset ->
    preset.riskModes.entries.firstOrNull { it.value == value }?.key ?: Tolerance.Default.takeIf { value in preset.defaultSafeModes }
}

/** Whether mode [value] is no looser than [tolerance]; a Full Session may pick any mode. */
internal fun modeAllowed(connection: HarnessConnection, value: String, tolerance: Tolerance) =
    tolerance == Tolerance.Full || modeTolerance(connection, value)?.let { it <= tolerance } == true

/**
 * [chosen] options with each MODE value looser than [tolerance] replaced by the mode for [tolerance], or the
 * strictest one offered when none fits (e.g. Strict), so lowering a Session's Risk tolerance never leaves its harness
 * looser. A mode of a harness with no preset is dropped.
 */
internal fun clampModes(connection: HarnessConnection, options: List<HarnessConfigOption>, chosen: Map<String, String>, tolerance: Tolerance): Map<String, String> {
    val modes = options.filter { it.category == HarnessOptionCategory.MODE }.map { it.id }.toSet()
    return chosen.mapNotNull { (id, value) ->
        if (id !in modes || modeAllowed(connection, value, tolerance)) id to value
        else (riskOption(connection, options, tolerance) ?: strictestMode(connection, options))?.let { id to it }
    }.toMap()
}

/** The strictest mode a preset maps that [options] offers. */
internal fun strictestMode(connection: HarnessConnection, options: List<HarnessConfigOption>): String? {
    val offered = options.firstOrNull { it.category == HarnessOptionCategory.MODE }?.values?.map { it.id }.orEmpty()
    return presetFor(connection)?.riskModes?.entries?.sortedBy { it.key }?.firstOrNull { it.value in offered }?.value
}

/** The mode value [connection]'s harness should start in for [tolerance], from its [options]; null means let the harness ask. */
internal fun riskOption(connection: HarnessConnection, options: List<HarnessConfigOption>, tolerance: Tolerance): String? {
    val mode = options.firstOrNull { it.category == HarnessOptionCategory.MODE } ?: return null
    return presetFor(connection)?.riskMode(tolerance, mode.values.map { it.id })
}
