package kinuvo.protocol.device

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.WireErrorReason
import kinuvo.protocol.connection.PresenceParams
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kinuvo.protocol.push.PushParams
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

sealed class DeviceError(override val code: String, override val message: String, override val data: JsonElement? = null) : OperationError {
    data class NotFound(val id: String) : DeviceError(WireErrorCode.NotFound, "No paired Device '$id'")
    data object BrowserCredentials : DeviceError(WireErrorCode.Unavailable, "Rotate browser credentials over HTTPS")
    data object CannotPair : DeviceError(WireErrorCode.Unavailable, "This Server can't pair Devices; pair with one started by `kinuvo serve` or the desktop app")
    /** Only a Device with management access may unpair another. */
    data object ManagementRequired : DeviceError(WireErrorCode.Forbidden, "This action requires management access", buildJsonObject { put("reason", WireErrorReason.Management) })
    /** A Device setting that can't be used, such as a push endpoint that isn't HTTPS; [reason] is worded for the user. */
    data class Invalid(val reason: String) : DeviceError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<DeviceError>(DeviceError::class, "devices", WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.Forbidden, WireErrorCode.InvalidParams)
}

object DeviceOperations : OperationFamily<DeviceError>(DeviceError, since = 9) {
    /** Replaces the tools this Device offers to Agents; a resend sets the same ones. */
    val Tools = command("device.tools", DeviceToolsParams.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    /** Sets where the Server pushes this Device's Notifications. */
    val Push = command("device.push", PushParams.serializer(), Unit.serializer(), Retry.Idempotent, Device, sensitive = true)
    /** Never resent: the Server has already replaced the credential, so a resend would rotate again and lose the one the Device got. */
    val RotateToken = command("device.rotateToken", Unit.serializer(), String.serializer(), Retry.Never, Device)
    /** Opens pairing for another Device. Never resent: a refresh replaces the code the first call opened. */
    val Pairing = command("pairing.code", PairingParams.serializer(), PairingCode.serializer(), Retry.Never, Management)
    val Paired = query("devices.list", Unit.serializer(), ListSerializer(PairedDeviceInfo.serializer()), Device)
    /** Unpairs a Device, closing its connections; a Device may revoke itself. */
    val Revoke = command("devices.revoke", DeviceRef.serializer(), Unit.serializer(), Retry.Idempotent, Device)
    /** Open to any authenticated caller, an execution link included, which holds no Device capability. */
    val Presence = command("client.presence", PresenceParams.serializer(), Unit.serializer(), Retry.Idempotent)
    /** Sent by the Server to a Device offering tools; the Device answers in the background too. */
    val Read = deviceCall("device.read", DeviceToolRequest.serializer(), DeviceToolResult.serializer(), Device)
    /** A Device paired, was revoked, connected, disconnected or changed its tools. */
    val DevicesChanged = event("devices.changed", Unit.serializer(), Device)
}
