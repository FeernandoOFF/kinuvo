package kinuvo.harness.builtin

import ai.koog.prompt.message.Message
import ai.koog.prompt.markdown.markdown
import ai.koog.prompt.message.MessagePart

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
