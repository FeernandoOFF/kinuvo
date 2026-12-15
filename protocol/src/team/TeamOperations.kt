package kinuvo.protocol.team

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.WireErrorReason
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.team.TeamChanged as TeamChangedValue
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed class TeamError(override val code: String, override val message: String, override val data: JsonElement? = null) : OperationError {
    data class Missing(val id: TeamId) : TeamError(WireErrorCode.NotFound, "No Team '$id'")
    data object Busy : TeamError(WireErrorCode.Conflict, "The Team is running")
    /** A member's Agent was deleted while the Team was being made or changed. */
    data class AgentMissing(val id: AgentId) : TeamError(WireErrorCode.NotFound, "No agent '$id'")
    /** A Team spec or message that can't be used, with [reason] worded for the user. */
    data class Invalid(val reason: String) : TeamError(WireErrorCode.InvalidParams, reason)
    /** Deciding an Approval takes management access, as in a member's own Session. */
    data object ManagementRequired : TeamError(WireErrorCode.Forbidden, "This action requires management access", buildJsonObject { put("reason", WireErrorReason.Management) })

    companion object : ErrorType<TeamError>(TeamError::class, "teams", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams, WireErrorCode.Forbidden)
}

object TeamOperations : OperationFamily<TeamError>(TeamError, since = 9) {
    val List = query("teams.list", Unit.serializer(), ListSerializer(TeamSnapshot.serializer()), Device)
    val Get = query("teams.get", TeamId.serializer(), TeamSnapshot.serializer(), Device)
    /** Makes a new Team with a server-made id and a new Session per member each time it is sent. */
    val Create = command("teams.create", TeamSpec.serializer(), TeamSnapshot.serializer(), Retry.Never, Device)
    /** A replay can add a removed member back with a new Session, or add a second one for a member whose first call landed unseen. */
    val Update = command("teams.update", UpdateTeamParams.serializer(), TeamSnapshot.serializer(), Retry.Never, Device)
    /** A resend answers `not_found` once the first call landed. */
    val Delete = command("teams.delete", TeamId.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    /** Adds the message to the log and starts a turn each time it is sent. */
    val Send = command("teams.send", TeamSendParams.serializer(), Unit.serializer(), Retry.Never, Device)
    /** Stops whichever turn runs when it arrives, so a late resend can stop a newer turn. */
    val Stop = command("teams.stop", TeamId.serializer(), Unit.serializer(), Retry.Never, Device)
    /** Answers an Approval only for a management Device. A resend answers `false`, because the interaction is already settled. */
    val Respond = command("teams.respond", TeamRespondParams.serializer(), Boolean.serializer(), Retry.Idempotent, Device)
    val TeamChanged = event("teams.changed", TeamChangedValue.serializer(), Device)
}
