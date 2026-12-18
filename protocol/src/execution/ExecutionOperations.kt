package kinuvo.protocol.execution

import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.session.*
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Link
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kinuvo.protocol.execution.RemoteReceipt as SubmissionReceipt

/** Where a failure has a message for the user, such as a Session or link that isn't there, bad input or an unreachable Server, it is [Invalid], [NotFound], [Conflict] or [Failed] with that message. */
sealed class ExecutionError(override val code: String, override val message: String) : OperationError {
    data object NoRemoteServers : ExecutionError(WireErrorCode.Unavailable, "Remote Servers unavailable")
    data object ConnectionInUse : ExecutionError(WireErrorCode.Conflict, "Connection has live Sessions")
    data object AgentInUse : ExecutionError(WireErrorCode.Conflict, "Agent has live Sessions")
    data object NativeAgentId : ExecutionError(WireErrorCode.Conflict, "Agent ID belongs to a native Agent")
    data object TunnelOff : ExecutionError(WireErrorCode.Unavailable, "Turn on Tailcat sharing to invite another Server")
    data object TunnelUnsupported : ExecutionError(WireErrorCode.Unavailable, "This Server cannot link through Tailcat")
    data object AlreadyLinked : ExecutionError(WireErrorCode.Conflict, "Another Server is already linked through this link code; make the link code again to replace it")
    data object AccessRevoked : ExecutionError(WireErrorCode.Forbidden, "Remote access revoked")
    data object NotExposed : ExecutionError(WireErrorCode.Forbidden, "Agent is not exposed")
    data object NotGranted : ExecutionError(WireErrorCode.Forbidden, "Session does not belong to this execution grant")
    /** Malformed input, such as a connection without a command or an address that isn't allowed; [reason] is worded for the user. */
    data class Invalid(val reason: String) : ExecutionError(WireErrorCode.InvalidParams, reason)
    /** A Session, Agent or link code that isn't there; [reason] is worded for the user. */
    data class NotFound(val reason: String) : ExecutionError(WireErrorCode.NotFound, reason)
    /** The state refuses the request, such as resuming a Session that isn't lost; [reason] is worded for the user. */
    data class Conflict(val reason: String) : ExecutionError(WireErrorCode.Conflict, reason)
    /** The harness or the other Server couldn't complete the request, such as one that is unreachable or an invite that expired; [reason] is worded for the user. */
    data class Failed(val reason: String) : ExecutionError(WireErrorCode.Unavailable, reason)

    companion object : ErrorType<ExecutionError>(ExecutionError::class, "execution", WireErrorCode.Unavailable, WireErrorCode.Conflict, WireErrorCode.Forbidden, WireErrorCode.InvalidParams, WireErrorCode.NotFound)
}

object ExecutionOperations : OperationFamily<ExecutionError>(ExecutionError, since = 9) {
    val Catalog = query("execution.catalog", Unit.serializer(), ExecutionCatalog.serializer(), Management)
    /** Carries the harness command's environment, which may hold keys. */
    val CheckConnection = query("execution.connection.check", HarnessConnection.serializer(), ExecutionProbe.serializer(), Management, sensitive = true)
    /** Carries the harness command's environment, which may hold keys. */
    val SaveConnection = command("execution.connection.save", HarnessConnection.serializer(), HarnessConnectionStatus.serializer(), Retry.Idempotent, Management, sensitive = true)
    val DeleteConnection = command("execution.connection.delete", ExecutionRef.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val SaveAgent = command("execution.agent.save", AgentRegistration.serializer(), AgentRegistration.serializer(), Retry.Idempotent, Management)
    val DeleteAgent = command("execution.agent.delete", ExecutionRef.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val Snapshot = query("execution.snapshot", ExecutionRef.serializer(), ExecutionSnapshot.serializer(), Device)
    /** Never resent: once the first landed the Session is no longer lost, so a resend is refused. */
    val Resume = command("execution.resume", ExecutionRef.serializer(), ExecutionSnapshot.serializer(), Retry.Never, Device)
    val Close = command("execution.close", ExecutionRef.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    val Grants = query("execution.exposure.list", Unit.serializer(), ListSerializer(ExposureGrant.serializer()), Management)
    /** Makes a new token for the link code and returns it. Never resent: the first token stops working. */
    val Grant = command("execution.exposure.grant", ExposureGrant.serializer(), String.serializer(), Retry.Never, Management)
    /** A private-tunnel invite for the link code [ExecutionRef.id]; fails when the tunnel is off. Never resent: it replaces the invite the first one made. */
    val Invite = command("execution.exposure.invite", ExecutionRef.serializer(), ExposureInvite.serializer(), Retry.Never, Management)
    val Revoke = command("execution.exposure.revoke", ExecutionRef.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    /** Lists the Agents the linked Server exposes. */
    val DiscoverRemote = query("execution.remote.discover", ExecutionRef.serializer(), RemoteExecutionResult.serializer(), Management)
    /** Carries the link's token, a secret. */
    val SaveRemote = command("execution.remote.save", SaveRemoteLink.serializer(), Unit.serializer(), Retry.Idempotent, Management, sensitive = true)
    /** Links a Server by the private-tunnel invite its Share Agents showed. Carries that invite, which works once. Never resent: the first spent it. */
    val JoinRemote = command("execution.remote.join", JoinRemoteLink.serializer(), Unit.serializer(), Retry.Never, Management, sensitive = true)
    /** What a linked Server asks of the Agents this one exposes, over its execution link. Never resent: `create` makes another Session and `send` another message. */
    val CallRemote = command("execution.remote.call", RemoteExecutionCall.serializer(), RemoteExecutionResult.serializer(), Retry.Never, Link)
    val RemotePolicy = query("execution.remote.policy", RemotePolicyParams.serializer(), RemotePolicyConfirmation.serializer(), Link)
    val RemoteAgents = query("execution.remote.agents", Unit.serializer(), ListSerializer(AgentInfo.serializer()), Link)
    val RemoteCreate = command("execution.remote.session.create", RemoteCreateParams.serializer(), SessionInfo.serializer(), Retry.Never, Link)
    val RemoteSend = command("execution.remote.send", RemoteSendParams.serializer(), SendResult.serializer(), Retry.Never, Link)
    val RemoteCancel = command("execution.remote.cancel", SessionParams.serializer(), Unit.serializer(), Retry.Idempotent, Link)
    val RemoteAnswer = command("execution.remote.answer", RemoteAnswerParams.serializer(), Boolean.serializer(), Retry.Idempotent, Link)
    val RemoteSession = view("execution.remote.session.view", SubscribeParams.serializer(), SessionSnapshot.serializer(), RemoteSessionDelta.serializer(), Link)
    val RemoteReceipt = query("execution.remote.receipt", RemoteReceiptParams.serializer(), SubmissionReceipt.serializer().nullable, Link)
    val RemoteHistory = query("execution.remote.session.historyRange", HistoryRangeParams.serializer(), HistoryRangePage.serializer(), Link)
    val ExecutionCatalogChanged = event("execution.catalog.changed", ExecutionCatalog.serializer(), Management)
}
