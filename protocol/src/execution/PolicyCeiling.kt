package kinuvo.protocol.execution

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.tool.ToolGroup
import kotlinx.serialization.Serializable

/** Origin constraints intersect the receiving Server's Policy; Trust never crosses the link. */
@Serializable
data class PolicyCeiling(
    val deny: DenyRules = DenyRules(),
    val tolerance: String,
    val scopes: List<PolicyScope> = emptyList(),
    val mandatoryAsk: Boolean = false,
)

@Serializable
data class PolicyScope(
    val names: Set<String>? = null,
    val groups: Set<ToolGroup>? = null,
    val toolsets: Set<String>? = null,
    val tolerance: String? = null,
    val ask: Set<String> = emptySet(),
)

@Serializable
data class RemotePolicyParams(val agentId: AgentId, val ceiling: PolicyCeiling, val sessionId: SessionId? = null)

@Serializable
data class RemotePolicyConfirmation(val ceiling: PolicyCeiling, val enforced: Boolean)

@Serializable
data class RemoteCreateParams(val agentId: AgentId, val ceiling: PolicyCeiling)

@Serializable
data class RemoteSendParams(val input: SendParams, val ceiling: PolicyCeiling)
