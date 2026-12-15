package kinuvo.protocol.computer

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** The Live view and input operations are refused for the Screens operations that replaced them. */
sealed class ComputerError(override val code: String, override val message: String) : OperationError {
    data object UseWatch : ComputerError(WireErrorCode.Unavailable, "Use bounded screens.watch")
    data object UseInput : ComputerError(WireErrorCode.Unavailable, "Use frame-bound screens.input")
    data object UseControl : ComputerError(WireErrorCode.Unavailable, "Use generation-bound screens.control")

    companion object : ErrorType<ComputerError>(ComputerError::class, "computers", WireErrorCode.Unavailable)
}

object ComputerOperations : OperationFamily<ComputerError>(ComputerError, since = 9) {
    /** Sent by the Server to a Device that lets Agents control it; answered in the background too. */
    val Act = deviceCall("computer.act", ComputerRequest.serializer(), ComputerResult.serializer(), Device)
    val List = query("computers.list", Unit.serializer(), ListSerializer(ComputerInfo.serializer()), Management)
    /** Refused; use `screens.watch`. */
    val Watch = command("computer.watch", WatchComputerParams.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    /** Refused; use `screens.input`. Never resent: a repeated tap, key or typing acts twice. */
    val Input = command("computer.input", ComputerInputParams.serializer(), ComputerFrame.serializer(), Retry.Never, Management, sensitive = true)
    /** Refused; use `screens.control`. Never resent: a late resend would take control back from a handover. */
    val Takeover = command("computer.takeover", TakeoverParams.serializer(), ComputerFrame.serializer(), Retry.Never, Management)
    /** A Live view frame, or a change of who controls a Computer, sent to the connections watching it. */
    val ComputerFrameEvent = event("computer.frame", ComputerFrame.serializer(), Management)
    /** A Computer became available, changed control or an Agent asked for a Takeover. */
    val ComputersChanged = event("computers.changed", ListSerializer(ComputerInfo.serializer()), Management)
}
