package kinuvo.protocol.agent

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.approval.TrustRules
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

sealed class AgentError(override val code: String, override val message: String) : OperationError {
    data class NotFound(val id: AgentId) : AgentError(WireErrorCode.NotFound, "No agent '$id'")
    data object ShellInUse : AgentError(WireErrorCode.Conflict, "Stop the agent's runs before changing where its shell runs")
    data object OnlyAgent : AgentError(WireErrorCode.Conflict, "Can't delete the only Agent")
    data class Running(val id: AgentId) : AgentError(WireErrorCode.Conflict, "Agent '$id' has an active run; stop it first")
    data object ReservedId : AgentError(WireErrorCode.Conflict, "Agent ID is reserved by an external registration")
    /** The change conflicts with the Server's state, with [reason] worded for the user. */
    data class Conflict(val reason: String) : AgentError(WireErrorCode.Conflict, reason)
    /** A setting or ID the Server can't accept, with [reason] worded for the user. */
    data class Invalid(val reason: String) : AgentError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<AgentError>(AgentError::class, "agents", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)
}

object AgentOperations : OperationFamily<AgentError>(AgentError, since = 9) {
    val List = query("agents.list", Unit.serializer(), ListSerializer(AgentInfo.serializer()), Device)
    val Get = query("agent.get", AgentRef.serializer(), AgentDetails.serializer(), Device)
    /** A resend after the Server created the Agent would make a second one from the same clone. */
    val Create = command("agent.create", CreateAgentParams.serializer(), AgentInfo.serializer(), Retry.Never, Management)
    val Update = command("agent.update", UpdateAgentParams.serializer(), AgentDetails.serializer(), Retry.Idempotent, Management)
    /** A late resend would delete an Agent created again under the same ID. */
    val Delete = command("agent.delete", AgentRef.serializer(), Unit.serializer(), Retry.Never, Management)
    /** Runs the given command on the Agent's shell; a resend would run it again. */
    val TestExec = command("exec.test", TestExecParams.serializer(), ExecTestResult.serializer(), Retry.Never, Management)
    /** Trust and Deny rules every Agent follows; a Server Deny rule wins over an Agent's Trust rule. */
    val ServerRules = query("rules.server", Unit.serializer(), TrustRules.serializer(), Management)
    val SaveServerRules = command("rules.saveServer", TrustRules.serializer(), TrustRules.serializer(), Retry.Idempotent, Management)
    /** Every Agent, after one was created, renamed or deleted. */
    val AgentsChanged = event("agents.changed", ListSerializer(AgentInfo.serializer()), Device)
}
