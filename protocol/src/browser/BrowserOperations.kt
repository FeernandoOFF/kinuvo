package kinuvo.protocol.browser

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable

sealed class BrowserError(override val code: String, override val message: String) : OperationError {
    data class NoAgent(val id: AgentId) : BrowserError(WireErrorCode.NotFound, "No agent '$id'")
    data object Unavailable : BrowserError(WireErrorCode.Unavailable, "Browser is unavailable on this Server")
    data object Managed : BrowserError(WireErrorCode.Unavailable, "Browser is managed by this Agent's harness and isn't available in Kinuvo")
    data object Disabled : BrowserError(WireErrorCode.Unavailable, "Browser is disabled for this Agent")
    data object UseScreens : BrowserError(WireErrorCode.Unavailable, "Use screens.control and frame-bound screens.input/command")
    /** The Browser couldn't read or save its window settings; [reason] is worded for the user. */
    data class SettingsFailed(val reason: String) : BrowserError(WireErrorCode.Unavailable, reason)

    companion object : ErrorType<BrowserError>(BrowserError::class, "browser", WireErrorCode.NotFound, WireErrorCode.Unavailable)
}

object BrowserOperations : OperationFamily<BrowserError>(BrowserError, since = 9) {
    val Presentation = query("browser.presentation", BrowserOwner.serializer(), BrowserPresentation.serializer(), Management)
    val SavePresentation = command("browser.savePresentation", BrowserPresentationRequest.serializer(), BrowserPresentation.serializer(), Retry.Idempotent, Management)
    val Tabs = query("browser.tabs", BrowserOwner.serializer(), ListSerializer(BrowserTab.serializer()), Management)
    /** Refused; use `screens.command`. Never resent: a repeated navigation, click or typing acts twice. */
    val Command = command("browser.command", kinuvo.protocol.browser.BrowserCommand.serializer(), BrowserFrame.serializer().nullable, Retry.Never, Management, sensitive = true)
    val BrowserChanged = event("browser.changed", BrowserOwner.serializer(), Management)
}
