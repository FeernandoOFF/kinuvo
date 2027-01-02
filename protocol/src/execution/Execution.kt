package kinuvo.protocol.execution

import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.surface.SurfaceAction
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
enum class ExecutionKind { Native, Acp, Remote, ClaudeCode, Codex }

@Serializable
sealed interface ExecutionConnection {
    /** The Server's own harness; it has nothing to configure, so it is never saved or sent. */
    @Serializable @SerialName("builtin")
    data object BuiltIn : ExecutionConnection

    @Serializable @SerialName("kinuvo.protocol.ExecutionConnection.Acp")
    data class Acp(val command: List<String>, val environment: Map<String, String> = emptyMap()) : ExecutionConnection
    /** The `claude` CLI driven natively; Kinuvo's Policy decides every tool call. */
    @Serializable @SerialName("claude-code")
    data class ClaudeCode(val executable: String = "claude", val model: String? = null) : ExecutionConnection
    /** The `codex` CLI driven natively; Kinuvo's Policy decides every tool call. */
    @Serializable @SerialName("codex")
    data class Codex(val executable: String = "codex", val model: String? = null) : ExecutionConnection
    /** Credentials stay in the Server's paired connection machinery. */
    @Serializable @SerialName("kinuvo.protocol.ExecutionConnection.Remote")
    data class Remote(val serverId: String) : ExecutionConnection
}

@Serializable
data class HarnessConnection(val id: String, val name: String, val connection: ExecutionConnection, val host: String? = null)

@Serializable
data class AgentRegistration(val id: AgentId, val name: String, val connectionId: String, val avatar: String? = null, val cwd: String? = null, val remoteAgentId: String? = null, val archived: Boolean = false)

@Serializable
data class ExecutionReadiness(val configured: Boolean, val online: Boolean, val reason: String? = null, val reasonCode: String? = null)

/** [options] and [policyTolerances] offer only settings whose Policy enforcement the adapter can prove. */
@Serializable
data class ExecutionCapabilities(val resume: Boolean = false, val cancel: Boolean = false, val questions: Boolean = false, val approvals: Boolean = false, val supportedMimeTypes: Set<String> = emptySet(), val mcp: Boolean = false, val options: List<HarnessConfigOption> = emptyList(), val policyTolerances: Set<String> = emptySet())

/** ACP config option categories; others pass through as reported. */
object HarnessOptionCategory {
    const val MODE = "mode"
    const val MODEL = "model"
    const val MODEL_CONFIG = "model_config"
    const val THOUGHT_LEVEL = "thought_level"
}

/**
 * A setting an external harness offers for its sessions (an ACP session config option), e.g. Claude Code's permission
 * mode or Codex's reasoning effort. [current] is the value a new session starts with; [legacyMode] when it was read from
 * ACP's deprecated session modes, which are set with `session/set_mode` instead.
 */
@Serializable
data class HarnessConfigOption(
    val id: String,
    val name: String,
    val category: String? = null,
    val values: List<HarnessOptionValue> = emptyList(),
    val current: String? = null,
    val description: String? = null,
    val legacyMode: Boolean = false,
)

@Serializable
data class HarnessOptionValue(val id: String, val name: String, val description: String? = null)

@Serializable
data class HarnessConnectionStatus(val config: HarnessConnection, val readiness: ExecutionReadiness, val capabilities: ExecutionCapabilities = ExecutionCapabilities())

@Serializable
data class ExecutionCatalog(val connections: List<HarnessConnectionStatus>, val agents: List<AgentRegistration>)

@Serializable
data class ExecutionRef(val id: String)

@Serializable
enum class ExecutionPhase { Idle, Running, RequiresAction, Lost }

/** Complete keyed messages, rather than append-only deltas, make replay idempotent. */
@Serializable
data class ExecutionMessage(val id: String, val role: String, val text: String, val payload: JsonElement? = null)

@Serializable
data class ExecutionSnapshot(
    val sessionId: SessionId,
    val phase: ExecutionPhase = ExecutionPhase.Idle,
    val messages: List<ExecutionMessage> = emptyList(),
    val pending: List<PendingInteraction> = emptyList(),
    val staged: Set<InteractionId> = emptySet(),
    val stopReason: String? = null,
    val externalSessionId: String? = null,
)

@Serializable
data class ExternalApprovalOption(val id: String, val label: String, val kind: String)

/** A model a harness offers its account. [default] is the one it uses when none is chosen; [older] ones are kept behind the current line. */
@Serializable
data class HarnessModel(val id: String, val name: String, val description: String? = null, val default: Boolean = false, val older: Boolean = false)

/** [models] is empty when the harness doesn't list them. */
@Serializable
data class ExecutionProbe(val readiness: ExecutionReadiness, val title: String? = null, val version: String? = null, val authenticated: Boolean? = null, val authMethods: JsonElement? = null, val models: List<HarnessModel> = emptyList())

/** Input-only link credential; never part of ExecutionCatalog. */
@Serializable
data class SaveRemoteLink(val id: String, val url: String, val token: String)
@Serializable
data class ExposureGrant(val id: String, val agentIds: Set<AgentId>, val expiresAt: Long? = null)
/** A secret private-tunnel invite for a link code: [invite] is the bare text, [link] the `kinuvo://link` form of it. [expiresAt] is ISO-8601. */
@Serializable
data class ExposureInvite(val invite: String, val link: String, val expiresAt: String) {
    override fun toString() = "ExposureInvite(expiresAt=$expiresAt)"
}
/** Links the Server that showed [invite] (a private-tunnel invite from its Share Agents) as [id]; no address or link code is needed. */
@Serializable
data class JoinRemoteLink(val id: String, val invite: String) {
    override fun toString() = "JoinRemoteLink(id=$id)"
}
@Serializable
data class RemoteExecutionResult(val agents: List<AgentInfo> = emptyList(), val snapshot: ExecutionSnapshot? = null, val accepted: Boolean = true)

@Serializable
data class RemoteAnswerParams(val agentId: AgentId, val response: RespondParams)

/** The next committed position at this frame; run events carry their own run id and event index. */
@Serializable
data class RemoteSessionDelta(val seq: Int, val change: SessionChange)

@Serializable
data class RemoteReceiptParams(val agentId: AgentId, val sessionId: SessionId, val submissionId: String)

/** Admission plus its later consumption, without input hashes or credentials. */
@Serializable
data class RemoteReceipt(val runId: String, val queued: Boolean, val consumingRunId: String? = null, val outcome: String? = null, val reason: String? = null)
