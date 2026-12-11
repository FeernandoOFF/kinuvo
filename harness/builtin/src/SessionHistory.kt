package kinuvo.harness.builtin

import kinuvo.harness.modelText
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionEntryIdentity
import kinuvo.protocol.session.identity
import kinuvo.protocol.tool.ToolNames
import kinuvo.harness.builtin.tools.RawSchemaToolDescriptor
import ai.koog.agents.core.tools.ToolDescriptor

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kinuvo.protocol.session.Attachment
import kotlinx.serialization.json.Json
import kinuvo.harness.SCREENSHOT_PREFIX

/** The latest compressed history followed by the Session's subsequent model entries. */
fun List<SessionEntry>.activeHistory(): List<SessionEntry> {
    val current = drop(indexOfLast { it is SessionEntry.ContextBreak } + 1)
    val at = current.indexOfLast { it is SessionEntry.Compaction && it.history.isNotEmpty() }
    val history = (if (at < 0) current else (current[at] as SessionEntry.Compaction).history + current.drop(at + 1)).flatMap { entry ->
        if (entry is SessionEntry.VoiceCall) entry.turns.map { if (it.user) SessionEntry.UserMessage(it.text, voice = true) else SessionEntry.AssistantMessage(it.text) } else listOf(entry)
    }.contextBeforeInput()
    val contextAt = history.indexOfLast { it is SessionEntry.Context }
    val activations = history.filterIsInstance<SessionEntry.Activation>().associateBy { it.name }
    return history.filterIndexed { index, entry -> (entry !is SessionEntry.Context || index == contextAt) &&
        (entry !is SessionEntry.Activation || activations[entry.name] === entry)
    }.filterNot { it is SessionEntry.ToolCall && it.parent != null || it is SessionEntry.ToolResult && it.parent != null || it is SessionEntry.Compaction || it is SessionEntry.Started || it is SessionEntry.Settings || it is SessionEntry.Details || it is SessionEntry.Reflection || it is SessionEntry.ReflectionReview || it is SessionEntry.Measurement || it is SessionEntry.Outcome || it is SessionEntry.Notice || it is SessionEntry.ContextHandoff || it is SessionEntry.Unknown || it is SessionEntry.RunStarted || it is SessionEntry.RunEnded || it is SessionEntry.InteractionResolved || it is SessionEntry.Discarded }
}

/**
 * A run's input is logged with its start, before the run composes its Context; the model still reads that Context first.
 * Metadata written meanwhile, e.g. a rename, doesn't separate the two.
 */
private fun List<SessionEntry>.contextBeforeInput(): List<SessionEntry> {
    val at = indexOfLast { it is SessionEntry.Context }
    var from = at
    var input = false
    while (from > 0) {
        val previous = this[from - 1]
        if (previous is SessionEntry.UserMessage || previous is SessionEntry.Activation || previous is SessionEntry.ToolReport) input = true
        else if (previous !is SessionEntry.Details && previous !is SessionEntry.Settings && previous !is SessionEntry.Notice) break
        from--
    }
    if (at < 0 || !input || getOrNull(from - 1) !is SessionEntry.RunStarted) return this
    return take(from) + this[at] + subList(from, at) + drop(at + 1)
}

/** The latest user message and what follows it, with the current [SessionEntry.Context] and Skill activations. */
/** Without searches blocked as repeats: the model only sees the real results, so it answers from them instead of echoing the block. */
fun List<SessionEntry>.withoutBlockedRepeats(): List<SessionEntry> {
    val blocked = filterIsInstance<SessionEntry.ToolResult>().filter { it.output == SEARCHED }.map { it.id }.toSet()
    return if (blocked.isEmpty()) this else filterNot { it is SessionEntry.ToolCall && it.id in blocked || it is SessionEntry.ToolResult && it.id in blocked }
}

fun List<SessionEntry>.latestTurn(retain: Set<SessionEntryIdentity> = emptySet()): List<SessionEntry> {
    val at = indexOfLast { it is SessionEntry.UserMessage }
    return if (at < 0) this else filterIndexed { index, entry -> index >= at || entry is SessionEntry.Context || entry is SessionEntry.Activation || entry.identity() in retain }
}

/** Drops all but the last [keep] tool results' screenshots, which are many and soon outdated, noting where one was. */
fun List<SessionEntry>.recentScreens(keep: Int = 3): List<SessionEntry> {
    var seen = 0
    return asReversed().map { entry ->
        val attachments = when (entry) {
            is SessionEntry.ToolResult -> entry.attachments
            is SessionEntry.UserMessage -> entry.attachments.takeIf { entry.text.startsWith(TOOL_FILES) }.orEmpty()
            else -> emptyList()
        }
        if (attachments.none { it.name.startsWith(SCREENSHOT_PREFIX) } || ++seen <= keep) entry
        else {
            val kept = attachments.filterNot { it.name.startsWith(SCREENSHOT_PREFIX) }
            when (entry) {
                is SessionEntry.ToolResult -> entry.copy(attachments = kept, output = entry.output + "\n(Its screenshot is no longer shown.)")
                is SessionEntry.UserMessage -> entry.copy(attachments = kept, text = entry.text + "\n(Its screenshot is no longer shown.)")
                else -> entry
            }
        }
    }.asReversed()
}

/** Rough token estimate (~4 chars per token) of what would be sent to the model. */
fun List<SessionEntry>.estimatedTokens(instructions: String, tools: List<ToolDescriptor> = emptyList()): Int =
    (instructions.length + tools.sumOf { it.toString().length + if (it is RawSchemaToolDescriptor) it.schema.toString().length else 0 } + sumOf {
        when (it) {
            is SessionEntry.VoiceCall -> it.turns.sumOf { turn -> turn.text.length }
            is SessionEntry.Context -> it.content.length
            is SessionEntry.UserMessage -> it.modelText.length + it.attachments.estimatedChars()
            is SessionEntry.AssistantMessage -> it.text.length
            is SessionEntry.Reasoning -> it.text.length + (it.encrypted?.length ?: 0)
            is SessionEntry.ToolCall -> if (it.parent == null) it.name.length + it.args.length else 0
            is SessionEntry.ToolResult -> if (it.parent == null) it.output.length + it.attachments.estimatedChars() else 0
            is SessionEntry.Compaction -> it.history.estimatedTokens("") * 4
            is SessionEntry.Activation -> it.content.length
            is SessionEntry.ToolReport -> it.tool.length + (it.callId?.value?.length ?: 0) + it.content.length
            is SessionEntry.ContextBreak, is SessionEntry.ContextHandoff, is SessionEntry.Unknown, is SessionEntry.RunStarted, is SessionEntry.RunEnded, is SessionEntry.InteractionResolved, is SessionEntry.Discarded, is SessionEntry.Started, is SessionEntry.Settings, is SessionEntry.Details, is SessionEntry.Reflection, is SessionEntry.ReflectionReview, is SessionEntry.Measurement, is SessionEntry.Outcome, is SessionEntry.Notice -> 0
        }
    }) / 4

private fun List<Attachment>.estimatedChars() = sumOf { a ->
    when {
        a.mimeType.startsWith("image/") -> 6400
        a.path != null -> minOf(a.size, PREVIEW_CHARS) + 400
        else -> a.size
    }
}

/** Skills activated in [this] history (user activations, activate_skill results, earlier compactions), latest per name. */
fun List<SessionEntry>.activations(): List<SessionEntry.Activation> {
    val current = drop(indexOfLast { it is SessionEntry.ContextBreak } + 1)
    val calls = current.filterIsInstance<SessionEntry.ToolCall>().filter { it.identity?.instance?.pluginId == "kinuvo.core" && it.identity?.localId == ToolNames.ACTIVATE_SKILL }.associateBy { it.id }
    val found = linkedMapOf<String, SessionEntry.Activation>()
    for (e in current) when (e) {
        is SessionEntry.Compaction -> e.history.activations().forEach { found[it.name] = it }
        is SessionEntry.Activation -> found[e.name] = e
        is SessionEntry.ToolResult -> if (!e.isError) calls[e.id]?.let { call ->
            val name = runCatching {
                Json.parseToJsonElement(call.args).jsonObject["name"]?.jsonPrimitive?.content
            }.getOrNull()
            if (name != null) found[name] = SessionEntry.Activation(name, e.output)
        }
        else -> Unit
    }
    return found.values.toList()
}
