package kinuvo.protocol.board

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

sealed class TaskError(override val code: String, override val message: String) : OperationError {
    data class NoTask(val id: String) : TaskError(WireErrorCode.NotFound, "No task '$id'")
    data class NoList(val name: String, val available: List<String>) : TaskError(WireErrorCode.NotFound, "No list '$name'; lists: ${available.joinToString()}")
    data class NoProvider(val id: String, val available: List<String>) : TaskError(WireErrorCode.NotFound, "No task provider '$id'; available: ${available.joinToString()}")
    data class NoAgent(val id: String) : TaskError(WireErrorCode.NotFound, "No agent '$id'")
    /** The task app refused access, with [reason] telling the user what to allow. */
    data class AccessDenied(val reason: String) : TaskError(WireErrorCode.Forbidden, reason)
    data object NoLists : TaskError(WireErrorCode.Unavailable, "No task lists; add one in your task app or in Settings")
    /** A task or setting the Server can't accept, with [reason] worded for the user. */
    data class Invalid(val reason: String) : TaskError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<TaskError>(TaskError::class, "tasks", WireErrorCode.NotFound, WireErrorCode.Forbidden, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)
}

object TaskOperations : OperationFamily<TaskError>(TaskError, since = 9) {
    val Lists = query("tasks.lists", Unit.serializer(), ListSerializer(TaskListInfo.serializer()), Device)
    val List = query("tasks.list", TasksParams.serializer(), ListSerializer(TaskInfo.serializer()), Device)
    val Create = command("task.create", CreateTaskParams.serializer(), TaskInfo.serializer(), Retry.Never, Device)
    /** A replay can reopen a Task the dispatcher has since moved on, or complete a recurring one twice. */
    val Update = command("task.update", UpdateTaskParams.serializer(), TaskInfo.serializer(), Retry.Never, Device)
    val Settings = query("tasks.settings", Unit.serializer(), TasksSetup.serializer(), Management)
    val SaveSettings = command("tasks.saveSettings", SaveTasksParams.serializer(), TasksSetup.serializer(), Retry.Idempotent, Management)
    /** Every list a task provider has, whether the Board shows it or not. */
    val ProviderLists = query("tasks.providerLists", TaskProviderRef.serializer(), ListSerializer(TaskListInfo.serializer()), Management)
    /** Asks the provider for access, then returns its lists. A resend can show the system's permission prompt again. */
    val Authorize = command("tasks.authorize", TaskProviderRef.serializer(), ListSerializer(TaskListInfo.serializer()), Retry.Never, Management)
    /** A Task changed on the Board, e.g. an Agent started or finished it. */
    val TaskChanged = event("task.changed", TaskInfo.serializer(), Device)
}
