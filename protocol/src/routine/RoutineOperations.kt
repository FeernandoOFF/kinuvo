package kinuvo.protocol.routine

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.routine.RoutinesChanged as RoutinesChangedValue
import kinuvo.protocol.routine.RoutineRan as RoutineRanValue

sealed class RoutineError(override val code: String, override val message: String) : OperationError {
    data class NotFound(val id: String) : RoutineError(WireErrorCode.NotFound, "No routine '$id'")
    data class NoAgent(val id: AgentId) : RoutineError(WireErrorCode.NotFound, "No agent '$id'")
    data class NoSession(val id: String) : RoutineError(WireErrorCode.NotFound, "No session '$id'")
    data object NoScheduler : RoutineError(WireErrorCode.Unavailable, "No server is running to run it; start one with `kinuvo serve` or the desktop app")
    /** A Routine the Server can't schedule, with [reason] worded for the user. */
    data class Invalid(val reason: String) : RoutineError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<RoutineError>(RoutineError::class, "routines", WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)
}

object RoutineOperations : OperationFamily<RoutineError>(RoutineError, since = 9) {
    val List = query("routines.list", AgentRef.serializer(), ListSerializer(Routine.serializer()), Management)
    val Create = command("routine.create", CreateRoutineParams.serializer(), Routine.serializer(), Retry.Never, Management)
    /** A replay can re-enable a one-shot Routine that already ran, with no next run. */
    val Update = command("routine.update", UpdateRoutineParams.serializer(), Routine.serializer(), Retry.Never, Management)
    /** A replay after the scheduler took the request starts another run. */
    val Run = command("routine.run", RoutineParams.serializer(), Unit.serializer(), Retry.Never, Management)
    val Remove = command("routine.remove", RoutineParams.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val RoutinesChanged = event("routines.changed", RoutinesChangedValue.serializer(), Device)
    val RoutineRan = event("routine.ran", RoutineRanValue.serializer(), Device)
}
