package kinuvo.server

import kinuvo.harness.HarnessNativeToolCall
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.tool.ToolGroup
import kinuvo.server.plugin.Action
import kinuvo.server.plugin.Assessment
import kinuvo.server.plugin.ShellCommand
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.ToolKind
import kinuvo.server.plugin.toolSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A native harness call as the [Policy] judges it: a facade of the tool the adapter named, never registered and never run.
 * The adapter's category and arguments are claims, so every call is High risk with no Trust rule lifting it; an Execute
 * call's command is checked like a shell command.
 */
internal class NativeTool private constructor(
    override val identity: ToolIdentity,
    override val kind: ToolKind,
    override val group: ToolGroup,
    private val title: String,
    private val command: String?,
    private val arguments: JsonObject,
    private val paths: List<String>,
) : Tool {
    override val descriptor = toolSpec(identity.key, title)

    val policyArguments: String get() = JsonObject(
        arguments.let { if (command == null) it else it + ("command" to JsonPrimitive(command)) }.let { if (paths.isEmpty()) it else it + ("paths" to JsonArray(paths.map(::JsonPrimitive))) },
    ).toString()

    override fun assess(args: JsonObject): Assessment {
        val parsed = command?.let(ShellCommand::parse)
        val assessed = parsed?.assess(emptyList())
        if (assessed != null && !assessed.actions.all { it.checked }) return assessed
        return Assessment(listOf(Action(Risk.High, listOf(title), trustable = false, floor = Risk.High)))
    }

    override suspend fun execute(args: JsonObject): String = error("A native harness call is decided, never run, by the Server")

    companion object {
        fun of(call: HarnessToolCall, native: HarnessNativeToolCall): NativeTool? {
            val execute = native.category == HarnessToolCategory.Execute
            val command = call.command
            val valid = call.executes == execute && (command?.isNotBlank() ?: !execute) &&
                (execute || command == null) && native.path?.isNotBlank() != false && native.url?.isNotBlank() != false &&
                native.paths.all { it.isNotBlank() } && (native.paths.isEmpty() || native.path == null)
            if (!valid) return null
            val group = when (native.category) {
                HarnessToolCategory.Execute, HarnessToolCategory.Read, HarnessToolCategory.Edit -> ToolGroup.Exec
                HarnessToolCategory.Network -> ToolGroup.Core
                HarnessToolCategory.Mcp, HarnessToolCategory.Other -> ToolGroup.External
            }
            return NativeTool(native.identity, if (execute) ToolKind.Shell else ToolKind.Standard, group, call.title, command, native.arguments, native.paths)
        }
    }
}
