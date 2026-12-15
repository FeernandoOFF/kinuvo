package kinuvo.protocol.session

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.WireErrorReason
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.RespondBatchParams
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.capability.CapabilitiesParams
import kinuvo.protocol.capability.SessionCapabilities
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kinuvo.protocol.reflection.ReviewReflectionParams
import kinuvo.protocol.agent.AgentRef
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The failures of [SessionOperations] and [ChatOperations]. */
sealed class SessionError(override val code: String, override val message: String, override val data: JsonElement? = null) : OperationError {
    data class NotFound(val id: SessionId) : SessionError(WireErrorCode.NotFound, "No session '$id'")
    data class NotOfAgent(val id: SessionId, val agentId: AgentId) : SessionError(WireErrorCode.NotFound, "No session '$id' for agent '$agentId'")
    data object Unknown : SessionError(WireErrorCode.NotFound, "Unknown Session")
    data object CannotResume : SessionError(WireErrorCode.Conflict, "This Session cannot resume")
    data class NoAgent(val id: AgentId) : SessionError(WireErrorCode.NotFound, "No agent '$id'")
    /** Deciding an Approval takes management access, however the answer is shaped. */
    data object ManagementRequired : SessionError(WireErrorCode.Forbidden, "This action requires management access", buildJsonObject { put("reason", WireErrorReason.Management) })
    /** A message, attachment, setting or answer the Server can't accept, with [reason] worded for the user. */
    data class Invalid(val reason: String) : SessionError(WireErrorCode.InvalidParams, reason)
    /** The Session's state doesn't allow the request, such as a run already active; [reason] is worded for the user. */
    data class Conflict(val reason: String) : SessionError(WireErrorCode.Conflict, reason)
    /** The Agent's harness can't take the input now, with [reason] worded for the user. */
    data class NotReady(val reason: String) : SessionError(WireErrorCode.Unavailable, reason)

    companion object : ErrorType<SessionError>(SessionError::class, "sessions", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams, WireErrorCode.Forbidden, WireErrorCode.Unavailable)
}

object SessionOperations : OperationFamily<SessionError>(SessionError, since = 9) {
    val List = query("sessions.list", SessionsParams.serializer(), SessionPage.serializer(), Device)
    val Get = query("session.get", SessionParams.serializer(), SessionInfo.serializer(), Device)
    /** Makes a new Session each time it is sent. */
    val Create = command("session.create", AgentRef.serializer(), SessionInfo.serializer(), Retry.Never, Device)
    val Update = command("session.update", UpdateSessionParams.serializer(), SessionInfo.serializer(), Retry.Idempotent, Device)
    val Configure = command("session.configure", ConfigureSessionParams.serializer(), SessionInfo.serializer(), Retry.Idempotent, Management)
    val Capabilities = query("session.capabilities", CapabilitiesParams.serializer(), SessionCapabilities.serializer(), Device)
    val HistoryRange = query("session.historyRange", HistoryRangeParams.serializer(), HistoryRangePage.serializer(), Device)
    val History = query("session.history", HistoryParams.serializer(), ListSerializer(SessionChange.Entry.serializer()), Device)
    /** Per connection, so a connection that is already subscribed gets a fresh snapshot. */
    val Subscribe = command("session.subscribe", SubscribeParams.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    val Unsubscribe = command("session.unsubscribe", UnsubscribeParams.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    /** Answers an Approval only for a management Device. A resend answers `false`, because the interaction is already settled. */
    val Respond = command("session.respond", RespondParams.serializer(), Boolean.serializer(), Retry.Idempotent, Device)
    val RespondBatch = command("session.respondBatch", RespondBatchParams.serializer(), Unit.serializer(), Retry.Never, Device)
    val SetHarnessOption = command("session.setHarnessOption", SetHarnessOptionParams.serializer(), SessionInfo.serializer(), Retry.Idempotent, Management)
    /** A resend of the same decision is already reviewed, so it changes nothing. */
    val ReviewReflection = command("reflection.review", ReviewReflectionParams.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    /** An Agent's chats: the first page, then the changes to it; apply deltas with [SessionPage.apply]. */
    val Sessions = view("sessions.view", SessionListParams.serializer(), SessionPage.serializer(), ListSerializer(SessionPageChange.serializer()), Device)
    val SessionChanged = event("session.changed", SessionInfo.serializer(), Device)
    val Updates = event("session.update", SessionUpdate.serializer(), Device)
    val CapabilitiesChanged = event("capabilities.changed", Unit.serializer(), Device)
}

object ChatOperations : OperationFamily<SessionError>(SessionError, since = 9) {
    /** Adds the message and starts or queues a turn each time it is sent: a submission id deduplicates retries within the Session. */
    val Send = command("chat.send", SendParams.serializer(), SendResult.serializer(), Retry.Never, Device)
    val CancelQueued = command("chat.cancelQueued", CancelQueuedParams.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    /** A resend finds nothing to stop, unless a newer run started since. */
    val Stop = command("chat.stop", StopParams.serializer(), Unit.serializer(), Retry.Idempotent, Device)
}
