package kinuvo.harness.codex

import kinuvo.harness.HarnessNativeToolCall
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.shownCommand
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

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
private const val MAX_SHOWN_ARGUMENTS = 200

/** The hooked tools the adapter decides: the shell (Execute), `apply_patch` (Edit) and a workspace MCP server's tools (Mcp). Everything else, known or not, is refused. */
internal class CodexCall(val name: String, val call: HarnessToolCall, val command: String?, val paths: List<String>, val summary: String? = null) {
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
    else -> throw CodexToolRefused("$name is not available".take(MAX_SHOWN))
}

internal fun mcpToolName(server: String, tool: String) = "mcp__${server}__$tool"

private const val McpInstance = "codex.mcp"

/**
 * The policy call for the hook's [name], which Codex sanitized, when it is exactly one tool of one of the turn's workspace [servers] (server to
 * listed tools); the identity is built from the server and tool as listed. Anything else, a Kinuvo-looking name included, is refused.
 */
internal fun mcpCall(servers: Map<String, Set<String>>, name: String, input: JsonObject): CodexCall {
    val matches = servers.flatMap { (server, tools) -> tools.filter { name == mcpToolName(callableName(server), callableName(it)) }.map { server to it } }
    val (server, tool) = matches.singleOrNull() ?: throw CodexToolRefused("MCP tools are not available")
    val native = HarnessNativeToolCall(ToolIdentity(PluginInstanceId(McpInstance, server), tool), HarnessToolCategory.Mcp, input)
    return CodexCall(name, HarnessToolCall(mcpToolName(server, tool), native = native), null, emptyList(), "Call ${shown(tool, 80)} on MCP server ${shown(server, 80)} with ${shown(redactSecrets(input.toString()), MAX_SHOWN_ARGUMENTS)}")
}

private fun quoted(word: String) = if (word.isNotEmpty() && word.all { it.isLetterOrDigit() || it in "_-./=:@%+," }) word else "'" + word.replace("'", "'\\''") + "'"

/** Variables whose values change which program runs or what it loads; any other value may be a secret and is hidden. */
private val ShownVariables = setOf(
    "PATH", "PYTHONPATH", "PYTHONHOME", "PYTHONSTARTUP", "NODE_OPTIONS", "NODE_PATH", "LD_PRELOAD", "LD_LIBRARY_PATH",
    "DYLD_INSERT_LIBRARIES", "DYLD_LIBRARY_PATH", "DYLD_FRAMEWORK_PATH", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH",
    "RUBYOPT", "RUBYLIB", "PERL5OPT", "PERL5LIB", "BASH_ENV", "ENV", "SHELL", "HOME",
)

internal fun shownVariable(entry: String): String {
    val name = entry.substringBefore('=')
    return if ('=' !in entry || name in ShownVariables) redactSecrets(entry) else "$name=<hidden>"
}

/** The policy call for starting a workspace stdio MCP server, as the shell's native Execute: its command line, with the working directory and the variables it is given; only values that change what runs are shown. */
internal fun launchCall(launch: McpLaunch): CodexCall {
    val line = (listOf(launch.command) + launch.args).joinToString(" ", transform = ::quoted)
    val input = buildJsonObject {
        put("command", line)
        launch.cwd?.let { put("workdir", it) }
        if (launch.env.isNotEmpty()) put("env", JsonArray(launch.env.map { JsonPrimitive(shownVariable(it)) }))
    }
    val native = HarnessNativeToolCall(nativeIdentity(COMMAND_TOOL), HarnessToolCategory.Execute, input)
    val extra = listOfNotNull(launch.cwd?.let { "in ${shown(it, 120)}" }, launch.env.takeIf { it.isNotEmpty() }?.let { "with ${shown(it.joinToString(" ", transform = ::shownVariable), 200)}" })
    return CodexCall(
        "Start MCP server", HarnessToolCall(COMMAND_TOOL, line, true, native), null, emptyList(),
        "Start MCP server ${shown(launch.server, 80)}: ${shown(line)}" + extra.joinToString("") { " $it" },
    )
}

internal fun webSearchCall() = HarnessToolCall(
    "Web search", native = HarnessNativeToolCall(nativeIdentity(WEB_SEARCH_TOOL), HarnessToolCategory.Network),
)

private const val BEGIN_PATCH = "*** Begin Patch"
private const val END_PATCH = "*** End Patch"
private const val ADD_FILE = "*** Add File: "
private const val DELETE_FILE = "*** Delete File: "
private const val UPDATE_FILE = "*** Update File: "
private const val MOVE_TO = "*** Move to: "
private const val END_OF_FILE = "*** End of File"
private const val ENVIRONMENT_ID = "*** Environment ID:"
private const val CONTEXT = "@@ "
private const val EMPTY_CONTEXT = "@@"

/** Rust's `char::is_whitespace`, which Codex's parser trims with; Kotlin's own `trim` differs (it keeps U+0085, for one). */
private fun Char.isRustWhitespace() = this in '\u0009'..'\u000D' || this == ' ' || this == '\u0085' || this == '\u00A0' || this == '\u1680' ||
    this in '\u2000'..'\u200A' || this == '\u2028' || this == '\u2029' || this == '\u202F' || this == '\u205F' || this == '\u3000'

private fun String.rustTrim() = trim { it.isRustWhitespace() }

private fun String.rustTrimEnd() = trimEnd { it.isRustWhitespace() }

private fun String.withoutCarriageReturn() = removeSuffix("\r")

private class PatchRefused : Exception()

/**
 * A port of the grammar of Codex 0.178's `apply_patch` parser (`parser.rs` and `streaming_parser.rs`, lenient mode), keeping only the paths: the
 * same lines are headers, the same lines belong to a hunk's body, and anything Codex would reject is refused here too, so every file Codex
 * could touch is a path we return. Added to that, a patch with a control character other than tab, CR or LF, an oversized one, one without a
 * file, with a blank or space-led path, or touching too many files is refused. A path may repeat (separate hunks); it is listed once.
 */
internal fun patchPaths(patch: String): List<String> {
    if (patch.length > MAX_PATCH_CHARS) throw CodexToolRefused("The patch is too large")
    if (patch.any { it.isISOControl() && it != '\t' && it != '\r' && it != '\n' }) throw CodexToolRefused("The patch contains control characters")
    val paths = try { PatchParser().parse(patch) } catch (e: PatchRefused) { throw CodexToolRefused("The patch is malformed") }
    if (paths.isEmpty()) throw CodexToolRefused("The patch touches no file")
    val distinct = paths.distinct()
    if (distinct.size > MAX_PATCH_PATHS) throw CodexToolRefused("The patch touches too many files")
    if (distinct.any { it.isBlank() || it.first().isRustWhitespace() }) throw CodexToolRefused("The patch names an invalid path")
    return distinct
}

private class PatchParser {
    private enum class Mode { NotStarted, Started, Add, Delete, Update, Ended }

    private class Chunk(var lines: Int = 0, var endOfFile: Boolean = false)

    private class Hunk(val chunks: MutableList<Chunk> = mutableListOf(), var moved: Boolean = false)

    private var mode = Mode.NotStarted
    private var hunk: Hunk? = null
    private var environment = false
    private val paths = mutableListOf<String>()

    fun parse(patch: String): List<String> {
        val trimmed = patch.rustTrim()
        if (trimmed.isEmpty()) throw PatchRefused()
        val lines = boundaries(trimmed.split('\n').map { it.withoutCarriageReturn() }).map { it.withoutCarriageReturn() }
        lines.dropLast(1).forEach(::process)
        val last = lines.last()
        if (last.rustTrim() == END_PATCH) {
            ensureUpdateIsNotEmpty()
            mode = Mode.Ended
        } else {
            process(last)
        }
        if (mode != Mode.Ended) throw PatchRefused()
        return paths
    }

    private fun boundaries(lines: List<String>): List<String> {
        if (strictBoundaries(lines)) return lines
        val first = lines.first()
        if ((first == "<<EOF" || first == "<<'EOF'" || first == "<<\"EOF\"") && lines.last().endsWith("EOF") && lines.size >= 4) {
            val inner = lines.subList(1, lines.size - 1)
            if (strictBoundaries(inner)) return inner
        }
        throw PatchRefused()
    }

    private fun strictBoundaries(lines: List<String>) = lines.isNotEmpty() && lines.first().rustTrim() == BEGIN_PATCH && lines.last().rustTrim() == END_PATCH

    private fun ensureUpdateIsNotEmpty() {
        val update = hunk ?: return
        if (update.chunks.isEmpty() && mode == Mode.Update) throw PatchRefused()
        if (update.chunks.lastOrNull()?.lines == 0) throw PatchRefused()
    }

    private fun headers(text: String): Boolean {
        if (mode == Mode.Started && text.startsWith(ENVIRONMENT_ID)) {
            if (environment || text.removePrefix(ENVIRONMENT_ID).rustTrim().isEmpty()) throw PatchRefused()
            environment = true
            return true
        }
        if (text == END_PATCH) {
            ensureUpdateIsNotEmpty()
            mode = Mode.Ended
            return true
        }
        val (next, prefix) = when {
            text.startsWith(ADD_FILE) -> Mode.Add to ADD_FILE
            text.startsWith(DELETE_FILE) -> Mode.Delete to DELETE_FILE
            text.startsWith(UPDATE_FILE) -> Mode.Update to UPDATE_FILE
            else -> return false
        }
        ensureUpdateIsNotEmpty()
        paths += text.removePrefix(prefix)
        hunk = if (next == Mode.Update) Hunk() else null
        mode = next
        return true
    }

    private fun process(line: String) {
        val trimmed = line.rustTrim()
        when (mode) {
            Mode.NotStarted -> if (trimmed == BEGIN_PATCH) mode = Mode.Started else throw PatchRefused()
            Mode.Started, Mode.Delete -> if (!headers(trimmed)) throw PatchRefused()
            Mode.Add -> if (!headers(trimmed) && !line.startsWith("+")) throw PatchRefused()
            Mode.Update -> update(line)
            Mode.Ended -> if (trimmed.isNotEmpty()) throw PatchRefused()
        }
    }

    private fun update(line: String) {
        val text = line.rustTrimEnd()
        if (headers(text)) return
        val hunk = hunk ?: throw PatchRefused()
        val chunks = hunk.chunks
        val isContext = text == EMPTY_CONTEXT || text.startsWith(CONTEXT)
        if (chunks.lastOrNull()?.endOfFile == true) {
            if (text.isEmpty()) return
            if (!isContext) throw PatchRefused()
        }
        if (chunks.isEmpty() && !hunk.moved && text.startsWith(MOVE_TO)) {
            hunk.moved = true
            paths += text.removePrefix(MOVE_TO)
            return
        }
        val lastEmpty = chunks.lastOrNull()?.lines == 0
        if (isContext) {
            if (lastEmpty) throw PatchRefused()
            chunks += Chunk()
            return
        }
        if (text == END_OF_FILE) {
            if (lastEmpty) throw PatchRefused()
            chunks.lastOrNull()?.endOfFile = true
            return
        }
        if (line.isEmpty() || line.startsWith(" ") || line.startsWith("+") || line.startsWith("-")) {
            if (chunks.isEmpty()) chunks += Chunk()
            chunks.last().lines++
            return
        }
        throw PatchRefused()
    }
}

private fun JsonObject.text(key: String): String {
    val value = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw CodexToolRefused("Missing or invalid '$key'")
    if (value.isBlank()) throw CodexToolRefused("Blank '$key'")
    return value
}

/** Text safe to show: control characters become spaces and the length is bounded. */
internal fun shown(text: String, limit: Int = MAX_SHOWN): String = text.map { if (it.isISOControl()) ' ' else it }.joinToString("").take(limit)

/** What an Approval shows: the exact command, the MCP tool called, or every file of a patch up to a bound. */
internal fun describe(call: CodexCall): String = call.command?.let(::shownCommand) ?: call.summary ?: run {
    val listed = call.paths.take(MAX_SHOWN_PATHS).joinToString(", ") { shown(it, 120) }
    val more = call.paths.size - MAX_SHOWN_PATHS
    "Edit $listed" + if (more > 0) " and $more more" else ""
}
