package kinuvo.harness.codex

import kotlinx.serialization.json.JsonPrimitive

/** Until the Policy gate lands (ADR 0055 step 8), no tool is authorized: every approval Codex asks for is refused. */
internal class CodexRequests(private val onDenied: suspend (itemId: String) -> Unit) : CodexRequestHandler {
    override suspend fun commandApproval(request: CommandApprovalRequest): ApprovalDecision {
        onDenied(request.itemId)
        val offered = request.availableDecisions?.mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
        return if (offered == null || ApprovalDecision.Decline.wire in offered) ApprovalDecision.Decline else ApprovalDecision.Cancel
    }

    override suspend fun fileChangeApproval(request: FileChangeApprovalRequest): ApprovalDecision {
        onDenied(request.itemId)
        return ApprovalDecision.Decline
    }
}
