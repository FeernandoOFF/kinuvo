package kinuvo.protocol.connection

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.ProtocolVersion
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.json.JsonElement

sealed class ConnectError(override val code: String, override val message: String, override val data: JsonElement? = null) : OperationError {
    data object AlreadyConnected : ConnectError(WireErrorCode.Conflict, "Already connected")
    /** Says which versions this Server speaks, so a Device can tell which side to update. */
    data object ProtocolMismatch : ConnectError(WireErrorCode.ProtocolMismatch, ProtocolVersion.Mismatch,
        ProtocolJson.encodeToJsonElement(ProtocolRange.serializer(), ProtocolRange(ProtocolVersion.Minimum, ProtocolVersion.Current)))
    data object Unpaired : ConnectError(WireErrorCode.Forbidden, "This device was unpaired")
    data object InvalidPairing : ConnectError(WireErrorCode.Forbidden, "Invalid or expired pairing code")

    companion object : ErrorType<ConnectError>(ConnectError::class, "connect", WireErrorCode.Conflict, WireErrorCode.ProtocolMismatch, WireErrorCode.Forbidden)
}

/** The legacy WebSocket handshake, handled by the runtime. HTTP and Direct transports use bootstrap instead. */
object ConnectionOperations : OperationFamily<ConnectError>(ConnectError, since = 9) {
    val Connect = command("connect", ConnectParams.serializer(), ConnectResult.serializer(), Retry.Never)
}
