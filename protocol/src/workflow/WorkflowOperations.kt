package kinuvo.protocol.workflow

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

sealed class WorkflowError(override val code: String, override val message: String) : OperationError {
    data class NotFound(val id: String) : WorkflowError(WireErrorCode.NotFound, "Workflow or run '$id' not found")
    data class Conflict(val reason: String) : WorkflowError(WireErrorCode.Conflict, reason)
    data class Invalid(val reason: String) : WorkflowError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<WorkflowError>(WorkflowError::class, "workflows", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)
}

object WorkflowOperations : OperationFamily<WorkflowError>(WorkflowError, since = 9) {
    val List = query("workflows.list", Unit.serializer(), ListSerializer(Workflow.serializer()), Management)
    val Get = query("workflows.get", WorkflowId.serializer(), Workflow.serializer(), Management)
    /** The caller supplies the id, so a late replay can recreate a deleted Workflow; read it to learn whether the first call landed. */
    val Create = command("workflows.create", Workflow.serializer(), Workflow.serializer(), Retry.Never, Management)
    /** A replay can re-enable a one-shot Workflow that already ran, with no next run. */
    val Update = command("workflows.update", Workflow.serializer(), Workflow.serializer(), Retry.Never, Management)
    /** Ids can be reused, so a late replay can delete a Workflow recreated under the same id. */
    val Delete = command("workflows.delete", WorkflowId.serializer(), Unit.serializer(), Retry.Never, Management)
    /** Starts a new run each time it is sent. */
    val Run = command("workflows.run", RunWorkflowParams.serializer(), WorkflowRun.serializer(), Retry.Never, Management)
    /** Starts a new run that keeps the Done steps of a failed or cancelled one. */
    val RetryRun = command("workflows.retry", WorkflowRunId.serializer(), WorkflowRun.serializer(), Retry.Never, Management)
    val Cancel = command("workflows.cancel", WorkflowRunId.serializer(), WorkflowRun.serializer(), Retry.Idempotent, Management)
    val Runs = query("workflows.runs", WorkflowId.serializer(), ListSerializer(WorkflowRun.serializer()), Management)
    /** Every Workflow, after one was created, updated or deleted. */
    val WorkflowsChanged = event("workflows.changed", ListSerializer(Workflow.serializer()), Device)
    val WorkflowRunChanged = event("workflows.runChanged", WorkflowRun.serializer(), Device)
}
