package kinuvo.harness.builtin

import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.session.ToolCallId
import kotlinx.serialization.json.*
import kinuvo.harness.queryWords
import kinuvo.harness.ModelEvent
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelError

internal class StreamResponse(private val identity: (String) -> ToolIdentity? = { null }) {
    var messageId: String? = null
    val text = StringBuilder()
    private val entries = mutableListOf<SessionEntry>()
    val reasoning get() = entries.filterIsInstance<SessionEntry.Reasoning>()
    val calls get() = entries.filterIsInstance<SessionEntry.ToolCall>()
    var finish: FinishReason? = null
        private set
    var visibleOutput = false
        private set
    var failure: Throwable? = null
    val success get() = finish != null && finish != FinishReason.Length && failure == null

    fun reset() { text.clear(); entries.clear(); finish = null; visibleOutput = false; failure = null }

    fun checkLength() {
        if (finish == FinishReason.Length)
            throw ModelFailure(ModelError.Incomplete("The model's response was truncated at its output length limit; the work is unfinished. Send another message to continue."))
    }

    fun event(event: ModelEvent) {
        when (event) {
            is ModelEvent.TextDelta -> { text.append(event.text); if (event.text.isNotEmpty()) visibleOutput = true }
            is ModelEvent.Reasoning -> {
                entries += SessionEntry.Reasoning(event.text, event.id, event.encrypted, messageId)
                if (event.text.isNotEmpty()) visibleOutput = true
            }
            is ModelEvent.ToolCall -> entries += SessionEntry.ToolCall(ToolCallId(event.id), event.name, event.arguments, identity(event.name))
            is ModelEvent.Finished -> finish = event.reason
            is ModelEvent.Failed -> failure = ModelFailure(event.error)
            is ModelEvent.ReasoningDelta -> if (event.text.isNotEmpty()) visibleOutput = true
        }
    }
}

internal const val SKIPPED_CALL = "Skipped: only one tool call is allowed per turn. Call this tool in the next response if still needed."

internal fun canonical(args: String) = runCatching { Json.parseToJsonElement(args).deterministic().toString() }.getOrDefault(args)

internal class RequestLimitReached : IllegalStateException()

const val SEARCHED = "You already searched for this; use the results above and answer."
const val ANSWER_NOW = "Answer the user's question now in a few sentences, using the tool results above. Don't ask the user to clarify, and don't say you'll remember or save anything; if the results don't answer it, say what you found and what's missing."
const val ANSWER_NUDGE = "Answer the user from these results unless something essential is missing. Don't ask the user to clarify."

internal fun searchWords(args: String): Set<String> = runCatching {
    val query = Json.parseToJsonElement(args).jsonObject["query"]?.jsonPrimitive?.content.orEmpty()
    queryWords(query)
}.getOrDefault(emptySet())

internal fun similarSearch(a: Set<String>, b: Set<String>) = a.isNotEmpty() && b.isNotEmpty() &&
    a.intersect(b).size.toDouble() / a.union(b).size >= 0.6
