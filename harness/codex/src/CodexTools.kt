package kinuvo.harness.codex

import kinuvo.harness.HarnessNativeToolCall
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal class CodexToolRefused(message: String) : Exception(message)

internal const val COMMAND_TOOL = "Bash"
internal const val PATCH_TOOL = "apply_patch"
internal const val WEB_SEARCH_TOOL = "web_search"

private val CodexInstance = PluginInstanceId("codex")

internal fun nativeIdentity(name: String) = ToolIdentity(CodexInstance, name)

private const val MAX_PATCH_CHARS = 1_000_000
private const val MAX_PATCH_PATHS = 100
private const val MAX_SHOWN = 300
private const val MAX_SHOWN_PATHS = 12

/** The hooked tools the adapter decides: the shell (Execute) and `apply_patch` (Edit). Everything else, known or not, is refused. */
internal class CodexCall(val name: String, val call: HarnessToolCall, val command: String?, val paths: List<String>) {
    val isPatch get() = name == PATCH_TOOL
}

/** The policy call for a hooked tool, keeping [input] whole; refuses unknown tools and malformed input. */
internal fun nativeCall(name: String, input: JsonObject): CodexCall = when (name) {
    COMMAND_TOOL -> {
        val command = input.text("command")
        CodexCall(name, HarnessToolCall(name, command, true, HarnessNativeToolCall(nativeIdentity(name), HarnessToolCategory.Execute, input)), command, emptyList())
    }
    PATCH_TOOL -> {
        val paths = patchPaths(input.text("command"))
        CodexCall(name, HarnessToolCall(name, null, false, HarnessNativeToolCall(nativeIdentity(name), HarnessToolCategory.Edit, input, paths = paths)), null, paths)
    }
    else -> throw CodexToolRefused(if (name.startsWith("mcp__")) "MCP tools are not available" else "$name is not available".take(MAX_SHOWN))
}

internal fun webSearchCall() = HarnessToolCall(
    "Web search", native = HarnessNativeToolCall(nativeIdentity(WEB_SEARCH_TOOL), HarnessToolCategory.Network),
)

private val PatchHeaders = listOf("*** Add File: ", "*** Delete File: ", "*** Update File: ")
private const val MOVE = "*** Move to: "

/**
 * Every path a patch adds, deletes, updates or moves to, in order. Headers are read as Codex reads them, ignoring leading whitespace, and any
 * line that starts with `***` and is not a known header in a valid place refuses the whole patch, as does a missing begin or end marker, no
 * file, a blank, padded or control-character path, a path named twice, an oversized patch or too many files.
 */
internal fun patchPaths(patch: String): List<String> {
    if (patch.length > MAX_PATCH_CHARS) throw CodexToolRefused("The patch is too large")
    val lines = patch.trim().split('\n').map { it.trim() }
    if (lines.firstOrNull() != "*** Begin Patch" || lines.last() != "*** End Patch") throw CodexToolRefused("The patch is malformed")
    val paths = mutableListOf<String>()
    var movable = false
    for (line in lines.subList(1, lines.size - 1)) {
        if (!line.startsWith("***")) {
            movable = false
            continue
        }
        val header = PatchHeaders.firstOrNull { line.startsWith(it) }
        when {
            header != null -> { paths += path(line.removePrefix(header)); movable = header == PatchHeaders[2] }
            line.startsWith(MOVE) && movable -> { paths += path(line.removePrefix(MOVE)); movable = false }
            line == "*** End of File" -> Unit
            else -> throw CodexToolRefused("The patch is malformed")
        }
    }
    if (paths.isEmpty()) throw CodexToolRefused("The patch touches no file")
    if (paths.size > MAX_PATCH_PATHS) throw CodexToolRefused("The patch touches too many files")
    if (paths.toSet().size != paths.size) throw CodexToolRefused("The patch names a path twice")
    return paths
}

private fun path(value: String): String {
    if (value.isBlank() || value != value.trim() || value.any { it.isISOControl() }) throw CodexToolRefused("The patch names an invalid path")
    return value
}

private fun JsonObject.text(key: String): String {
    val value = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw CodexToolRefused("Missing or invalid '$key'")
    if (value.isBlank()) throw CodexToolRefused("Blank '$key'")
    return value
}

/** Text safe to show: control characters become spaces and the length is bounded. */
internal fun shown(text: String, limit: Int = MAX_SHOWN): String = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").take(limit)

/** What an Approval shows: the exact command, or every file of a patch up to a bound. */
internal fun describe(call: CodexCall): String = call.command?.let(::shown) ?: run {
    val listed = call.paths.take(MAX_SHOWN_PATHS).joinToString(", ") { shown(it, 120) }
    val more = call.paths.size - MAX_SHOWN_PATHS
    "Edit $listed" + if (more > 0) " and $more more" else ""
}
