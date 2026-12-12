package kinuvo.harness

import kinuvo.protocol.session.MessageInput
import kinuvo.protocol.surface.SurfaceAction

import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.AttachmentData
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.RunId

/** Ordered SessionLog boundary. Commit appends an identity-reconciled batch; it never upserts saved entries. */
interface ExecutionSink {
    suspend fun publish(event: AgentEvent)
    suspend fun commit(entries: List<SessionEntry>)
}

data class ExecutionInput(
    val text: String,
    val attachments: List<AttachmentData> = emptyList(),
    val action: SurfaceAction? = null,
    val kind: RunKind = RunKind.Chat(),
    val runId: RunId? = null,
    val mcp: McpServerDescriptor? = null,
    val instructions: String? = null,
    val inputs: List<MessageInput> = emptyList(),
    val steering: suspend () -> List<SessionEntry> = { emptyList() },
    val onSetupFailure: (suspend (Exception) -> Unit)? = null,
    /** Called once the run is composed, just before its prompt goes to the model. */
    val onComposed: (() -> Unit)? = null,
    /** Harness option choices, by option id, to apply before the prompt. */
    val options: Map<String, String> = emptyMap(),
    /** The id the user message is logged under, so a queued message can be recognized after a restart. */
    val submissionId: String? = null,
    /** The Server already logged [admission] with the run's start, so the run doesn't log it again. */
    val admitted: Boolean = false,
)

/** What a built-in chat run logs as its input, in order: its Skill activation, its background report and the user's message. */
fun ExecutionInput.admission(): List<SessionEntry> {
    val chat = kind as? RunKind.Chat ?: return emptyList()
    val message = if (text.isNotBlank() || chat.attachments.isNotEmpty() || inputs.isNotEmpty())
        SessionEntry.UserMessage(text, null, chat.attachments, chat.voice, submissionId = submissionId, action = action, inputs = inputs) else null
    return listOfNotNull(chat.activation, chat.report, message)
}

/** Source insertion identity; null means unavailable, never rejection or foreground completion. */
data class ExecutionAcceptance(val messageId: String? = null)

/** HTTP MCP access for this execution Session. Never include credentials in diagnostics. */
class McpServerDescriptor(val url: String, val authorization: String, val toolNames: Set<String> = emptySet()) {
    override fun toString() = "McpServerDescriptor($url)"
}
