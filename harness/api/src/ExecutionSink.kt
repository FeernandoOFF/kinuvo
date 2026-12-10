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
    /** Harness option choices, by option id, to apply before the prompt. */
    val options: Map<String, String> = emptyMap(),
    /** The id the user message is logged under, so a queued message can be recognized after a restart. */
    val submissionId: String? = null,
)

/** Source insertion identity; null means unavailable, never rejection or foreground completion. */
data class ExecutionAcceptance(val messageId: String? = null)

/** HTTP MCP access for this execution Session. Never include credentials in diagnostics. */
class McpServerDescriptor(val url: String, val authorization: String, val toolNames: Set<String> = emptySet()) {
    override fun toString() = "McpServerDescriptor($url)"
}
