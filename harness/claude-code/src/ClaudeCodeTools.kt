package kinuvo.harness.claudecode

import kinuvo.harness.HarnessNativeToolCall
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.shownCommand
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

internal class ClaudeCodeToolRefused(message: String) : Exception(message)

internal val EnabledNativeTools = linkedSetOf("Bash", "Read", "Glob", "Grep", "Edit", "Write", "WebFetch", "WebSearch")

internal val DisabledNativeTools = linkedSetOf(
    "Task", "Agent", "TodoWrite", "MultiEdit", "NotebookEdit", "Skill", "SlashCommand", "AskUserQuestion", "EnterPlanMode", "ExitPlanMode",
    "TaskCreate", "TaskUpdate", "TaskGet", "TaskList", "TaskOutput", "TaskStop", "KillShell", "Monitor", "PowerShell", "ToolSearch",
    "ListMcpResourcesTool", "ReadMcpResourceTool",
)

private val ClaudeCodeInstance = PluginInstanceId("claude-code")

internal fun nativeIdentity(name: String) = ToolIdentity(ClaudeCodeInstance, name)

/** The identity of a tool this adapter knows, enabled or not; null for MCP and unknown tools. */
internal fun knownIdentity(name: String) = if (name in EnabledNativeTools || name in DisabledNativeTools) nativeIdentity(name) else null

/** The policy call for a CLI tool, keeping [input] whole; refuses unknown, disabled and malformed calls. */
internal fun nativeCall(name: String, input: JsonObject): HarnessToolCall {
    fun call(category: HarnessToolCategory, path: String? = null, url: String? = null, command: String? = null) =
        HarnessToolCall(name, command, command != null, HarnessNativeToolCall(nativeIdentity(name), category, input, path, url))
    return when (name) {
        "Bash" -> {
            val command = input.text("command")
            if (input["run_in_background"].let { it != null && (it as? JsonPrimitive)?.booleanOrNull != false }) throw ClaudeCodeToolRefused("Background commands are not available")
            call(HarnessToolCategory.Execute, command = command)
        }
        "Read" -> call(HarnessToolCategory.Read, path = input.text("file_path"))
        "Glob", "Grep" -> {
            input.text("pattern")
            call(HarnessToolCategory.Read, path = if ("path" in input) input.text("path") else null)
        }
        "Edit" -> {
            input.text("old_string", blank = true)
            input.text("new_string", blank = true)
            call(HarnessToolCategory.Edit, path = input.text("file_path"))
        }
        "Write" -> {
            input.text("content", blank = true)
            call(HarnessToolCategory.Edit, path = input.text("file_path"))
        }
        "WebFetch" -> {
            input.text("prompt", blank = true)
            call(HarnessToolCategory.Network, url = input.text("url"))
        }
        "WebSearch" -> {
            input.text("query")
            call(HarnessToolCategory.Network)
        }
        else -> throw ClaudeCodeToolRefused(
            if (name.startsWith("mcp__")) "MCP tools are not available" else if (name in DisabledNativeTools) "$name is not available" else "Unknown tool",
        )
    }
}

private fun JsonObject.text(key: String, blank: Boolean = false): String {
    val value = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ClaudeCodeToolRefused("Missing or invalid '$key'")
    if (!blank && value.isBlank()) throw ClaudeCodeToolRefused("Blank '$key'")
    return value
}

private const val MAX_SHOWN = 300

private val Address = Regex("""[a-zA-Z][a-zA-Z0-9+.-]*://\S+""")

internal fun host(url: String): String? =
    url.takeIf { "://" in it }?.substringAfter("://")?.substringBefore('/')?.substringBefore('?')?.substringBefore('#')
        ?.substringAfterLast('@')?.substringBefore(':')?.takeIf { it.isNotBlank() }

/** The sign-in part of an address, the only thing an Approval hides of a command; plain characters only, so nothing a shell would run is hidden. */
private val Credentials = Regex("""://[\w.~%+:-]+@""")

/** Text safe to show: control characters become spaces, addresses shrink to their host, and the length is bounded. */
internal fun shown(text: String, limit: Int = MAX_SHOWN): String =
    Address.replace(text) { host(it.value) ?: "a link" }.map { if (it.isISOControl()) ' ' else it }.joinToString("").take(limit)

internal fun describe(call: HarnessToolCall): String? {
    val native = call.native ?: return null
    call.command?.let { return shownCommand(Credentials.replace(it, "://…@")) }
    val text = native.path ?: native.url?.let { "Fetch ${host(it) ?: "a link"}" } ?: (native.arguments["query"] as? JsonPrimitive)?.content
    return text?.let(::shown)
}
