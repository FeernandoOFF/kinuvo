package kinuvo.protocol.surface

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.serializer

sealed class SurfaceError(override val code: String, override val message: String) : OperationError {
    /** The URL can't be fetched as an image; [reason] is worded for the user. */
    data class Invalid(val reason: String) : SurfaceError(WireErrorCode.InvalidParams, reason)
    /** The fetch failed or returned something unusable; [reason] is worded for the user. */
    data class Failed(val reason: String) : SurfaceError(WireErrorCode.Unavailable, reason)

    companion object : ErrorType<SurfaceError>(SurfaceError::class, "surfaces", WireErrorCode.InvalidParams, WireErrorCode.Unavailable)
}

object SurfaceOperations : OperationFamily<SurfaceError>(SurfaceError, since = 9) {
    /** Fetches a Surface's image through the Server; changes nothing. */
    val Image = query("surfaces.image", SurfaceImageParams.serializer(), SurfaceImage.serializer(), Device)
    /** Replaces the catalogs this connection renders, so a resend leaves the same state. */
    val Catalogs = command("surfaces.catalogs", SurfaceCatalogsParams.serializer(), Unit.serializer(), Retry.Idempotent, Device)
}
