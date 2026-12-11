package kinuvo.server.tools

import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.tool.ToolNames
import kinuvo.server.execution.handoffItems
import kinuvo.server.plugin.CoreTool
import kinuvo.server.plugin.ParameterType
import kinuvo.server.plugin.ToolParameter
import kinuvo.server.plugin.toolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

private const val MaxChars = 24_000
private const val DefaultSpan = 20

/** Reads items of the calling Session's transcript by position, since its last Context break, e.g. ones a Context handoff omitted. [entries] is that Session's log. */
class SessionHistoryTool(private val entries: suspend () -> List<SessionEntry>) : CoreTool {
    override val descriptor = toolSpec(
        name = ToolNames.SESSION_HISTORY,
        description = "Read earlier items of this Session's transcript by position (#12 in a handoff), e.g. ones a handoff omitted.",
        requiredParameters = listOf(ToolParameter("from", "First position to read", ParameterType.Integer)),
        optionalParameters = listOf(ToolParameter("to", "Last position to read; default from + ${DefaultSpan - 1}", ParameterType.Integer)),
    )

    override suspend fun execute(args: JsonObject): String {
        val from = requireNotNull(args["from"]?.jsonPrimitive?.intOrNull) { "from must be an integer" }
        val to = args["to"]?.jsonPrimitive?.intOrNull ?: (from + DefaultSpan - 1)
        require(from >= 0 && to >= from) { "from must be at least 0 and not above to" }
        val log = entries().withIndex().toList()
        val start = log.lastOrNull { it.value is SessionEntry.ContextBreak }?.index ?: -1
        val items = handoffItems(log, messageChars = 8_000, outputChars = 4_000).filter { it.seq > start && it.seq in from..to }
        if (items.isEmpty()) return "No items at #$from-#$to."
        val out = StringBuilder()
        for (item in items) {
            val line = "[#${item.seq} ${item.kind.name.lowercase()}]\n${item.text}\n"
            if (out.length + line.length > MaxChars) { out.append("[Stopped at the size limit; continue from #${item.seq}.]"); break }
            out.append(line)
        }
        return out.toString().trimEnd()
    }
}
