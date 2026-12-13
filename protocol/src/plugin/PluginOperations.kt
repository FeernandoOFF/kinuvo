package kinuvo.protocol.plugin

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.serializer

sealed class PluginError(override val code: String, override val message: String) : OperationError {
    data class NoPlugin(val pluginId: String) : PluginError(WireErrorCode.NotFound, "No plugin '$pluginId'")
    data class NotInstalled(val instance: PluginInstanceId) : PluginError(WireErrorCode.NotFound, "${instance.pluginId}/${instance.instanceId} isn't installed")
    data class Installed(val instance: PluginInstanceId) : PluginError(WireErrorCode.Conflict, "${instance.pluginId}/${instance.instanceId} is already installed")
    /** Settings the plugin turned down, or approval of access it doesn't request; [reason] is worded for the user. */
    data class Invalid(val reason: String) : PluginError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<PluginError>(PluginError::class, "plugins", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)
}

/** Plugin installation instances (ADR 0054): settings schemas and values, and approval of requested access. */
object PluginOperations : OperationFamily<PluginError>(PluginError, since = 9) {
    val Installations = query("plugin.installations", Unit.serializer(), PluginInstallations.serializer(), Management)
    val Installation = query("plugin.installation", PluginInstanceRef.serializer(), PluginInstallation.serializer(), Management)
    /** Never resent: a resend after an uncertain outcome reports [PluginError.Installed]; read the installation instead. */
    val Install = command("plugin.install", InstallPluginParams.serializer(), PluginInstallation.serializer(), Retry.Never, Management, sensitive = true)
    /** Saves the same settings again on a resend. */
    val Configure = command("plugin.configure", ConfigurePluginParams.serializer(), PluginInstallation.serializer(), Retry.Idempotent, Management, sensitive = true)
    /** Approving an instance that isn't installed yet installs it without settings, so its access can be allowed before the first save. */
    val Approve = command("plugin.approve", ApprovePluginParams.serializer(), PluginInstallation.serializer(), Retry.Idempotent, Management)
    /** Removing a missing installation succeeds, so a resend leaves the same state. */
    val Uninstall = command("plugin.uninstall", PluginInstanceRef.serializer(), Unit.serializer(), Retry.Idempotent, Management)
}
