package kinuvo.protocol.screen

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.browser.BrowserOwner
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer

/** Params that are malformed, such as a bad input batch, are `invalid_params` with a message for the user; hitting the subscription cap is a [Conflict]. */
sealed class ScreenError(override val code: String, override val message: String) : OperationError {
    data class NoComputer(val id: String) : ScreenError(WireErrorCode.NotFound, "No Computer '$id'")
    data class NoAgent(val id: AgentId) : ScreenError(WireErrorCode.NotFound, "No agent '$id'")
    data class NoTab(val id: String) : ScreenError(WireErrorCode.NotFound, "No Browser tab '$id'")
    data object NoSubscription : ScreenError(WireErrorCode.NotFound, "Unknown Screen subscription")
    /** The control, frame or tab state the request was made against has changed; [reason] is worded for the user. */
    data class Conflict(val reason: String) : ScreenError(WireErrorCode.Conflict, reason)
    data object BrowserUnavailable : ScreenError(WireErrorCode.Unavailable, "Browser is unavailable on this Server")
    data object BrowserDisabled : ScreenError(WireErrorCode.Unavailable, "Browser is disabled for this Agent")
    /** Malformed params, such as an unknown source or a bad input batch; [reason] is worded for the user. */
    data class Invalid(val reason: String) : ScreenError(WireErrorCode.InvalidParams, reason)
    data object BrowserManaged : ScreenError(WireErrorCode.Unavailable, "Browser is managed by this Agent's harness and isn't available in Kinuvo")

    companion object : ErrorType<ScreenError>(ScreenError::class, "screens", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)
}

object ScreenOperations : OperationFamily<ScreenError>(ScreenError, since = 9) {
    /** Opens a new tab each time it is sent. */
    val Open = command("screens.open", ScreenOpen.serializer(), ScreenInfo.serializer(), Retry.Never, Management)
    val List = query("screens.list", BrowserOwner.serializer().nullable, ListSerializer(ScreenInfo.serializer()), Management)
    /** Starts a frame subscription on this connection, and each send starts another, up to a limit. */
    val Watch = command("screens.watch", ScreenWatch.serializer(), ScreenSubscription.serializer(), Retry.Never, Management)
    /** Subscriptions belong to one connection, so after a reconnect a resend would reach another one. */
    val Unwatch = command("screens.unwatch", String.serializer(), Unit.serializer(), Retry.Never, Management)
    /** Acknowledges one frame of one connection's subscription; a second ack of the same frame is refused as a conflict. */
    val Ack = command("screens.ack", ScreenFrameAck.serializer(), Unit.serializer(), Retry.Never, Management)
    /** Bound to a control generation: once the first landed, a resend is a conflict, so the caller reads the control state instead. */
    val Control = command("screens.control", ScreenControlRequest.serializer(), ScreenControl.serializer(), Retry.Never, Management)
    /** An input event, bound to a frame and a sequence number; a resend after a reconnect has no subscription to land on. */
    val Input = command("screens.input", ScreenInputRequest.serializer(), ScreenInputResult.serializer(), Retry.Never, Management)
    /** Navigates, resizes or closes a tab. Not bound to a frame, so a resend repeats it on whatever the tab shows by then. */
    val Command = command("screens.command", ScreenCommand.serializer(), Unit.serializer(), Retry.Never, Management)
    val ScreensChanged = event("screens.changed", BrowserOwner.serializer().nullable, Management)
    val ScreenFrame = event("screens.frame", kinuvo.protocol.screen.ScreenFrame.serializer(), Management)
    val ScreenStatus = event("screens.status", ScreenStreamStatus.serializer(), Management)
}
