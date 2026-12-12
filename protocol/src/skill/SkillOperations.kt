package kinuvo.protocol.skill

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

sealed class SkillError(override val code: String, override val message: String) : OperationError {
    data class NoAgent(val id: AgentId) : SkillError(WireErrorCode.NotFound, "No agent '$id'")
    data class NoSkill(val name: String) : SkillError(WireErrorCode.NotFound, "No skill '$name'")
    data class NotInScope(val name: String, val scope: String) : SkillError(WireErrorCode.NotFound, "No skill '$name' in $scope skills")
    /** A name, frontmatter or file path that can't be saved; [reason] is worded for the user. */
    data class Invalid(val reason: String) : SkillError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<SkillError>(SkillError::class, "skills", WireErrorCode.NotFound, WireErrorCode.InvalidParams)
}

object SkillOperations : OperationFamily<SkillError>(SkillError, since = 9) {
    /** Every Skill the Agent can see, including shadowed ones (not [SkillInfo.active]). */
    val List = query("skills.list", AgentRef.serializer(), ListSerializer(SkillInfo.serializer()), Device)
    val Get = query("skill.get", SkillParams.serializer(), SkillDetails.serializer(), Device)
    val Save = command("skill.save", SaveSkillParams.serializer(), SkillInfo.serializer(), Retry.Idempotent, Management)
    /** Never resent: without a scope it deletes the Skill the Agent uses, so a late resend would delete the shared Skill it shadowed. */
    val Delete = command("skill.delete", SkillParams.serializer(), Unit.serializer(), Retry.Never, Management)
}
