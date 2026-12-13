package kinuvo.harness.builtin

import ai.koog.agents.core.agent.session.AIAgentLLMWriteSession
import ai.koog.agents.core.dsl.extension.HistoryCompressionStrategy
import ai.koog.prompt.message.Message
import ai.koog.prompt.markdown.markdown
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo

/** Koog's summarizer, with text chunks bounded even when one tool result exceeds the context window. */
internal class HistoryCompression(private val inputTokens: () -> Int) : HistoryCompressionStrategy() {
    override suspend fun compress(llmSession: AIAgentLLMWriteSession, memoryMessages: List<Message>) {
        val original = llmSession.prompt
        var remaining = transcript(original.messages)
        var summary = emptyList<Message.Assistant>()
        // Reserve space for Koog's summary request and message framing.
        val chars = (inputTokens() - 512) * 4
        check(chars > 0) { "The model's context window is too small for Compaction" }
        do {
            val previous = summary.sumOf { it.textContent().length }
            val available = chars - previous
            check(available > 0) { "Compaction summary exceeds the model's context budget" }
            val chunk = remaining.takeWhole(available)
            remaining = remaining.drop(chunk.length)
            llmSession.prompt = original.withMessages { summary + Message.User(chunk, RequestMetaInfo.Empty) }
            summary = compressPromptIntoTLDR(llmSession)
        } while (remaining.isNotEmpty())
        llmSession.prompt = original.withMessages { summary }
    }
}

/** [messages] as the text Compaction summarizes. */
internal fun transcript(messages: List<Message>) = messages.joinToString("\n\n") { message ->
    "${message.role}: " + message.parts.joinToString("\n") { part -> when (part) {
        is MessagePart.Text -> part.text
        is MessagePart.Tool.Call -> "Call ${part.tool} (${part.id}): ${part.args}"
        is MessagePart.Tool.Result -> "Result ${part.tool} (${part.id}, error=${part.isError}): ${part.output}"
        is MessagePart.Reasoning -> (part.summary ?: part.content).joinToString("\n")
        is MessagePart.Attachment -> "[Earlier attachment]"
    } }
}

/** The Compaction request sent after each chunk, as Koog's summarizer words it. */
internal val SUMMARIZE: String = markdown {
    +"Create a comprehensive summary of this conversation."
    br()
    +"Include the following in your summary:"
    numbered {
        item("Key objectives and problems being addressed")
        item("All tools used along with their purpose and outcomes")
        item("Critical information discovered or generated")
        item("Current progress status and conclusions reached")
        item("Any pending questions or unresolved issues")
    }
    br()
    +"FORMAT YOUR SUMMARY WITH CLEAR SECTIONS for easy reference, including:"
    bulleted {
        item("Key Objectives")
        item("Tools Used & Results")
        item("Key Findings")
        item("Current Status")
        item("Next Steps")
    }
    br()
    +"This summary will be the ONLY context available for continuing this conversation, along with the system message."
    +"Ensure it contains ALL essential information needed to proceed effectively."
}
