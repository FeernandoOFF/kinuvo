package kinuvo.protocol.session

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry

sealed class AttachmentError(override val code: String, override val message: String) : OperationError {
    /** The file can't be attached, such as a bad name, an unsupported or oversized file; [reason] is worded for the user. */
    data class Invalid(val reason: String) : AttachmentError(WireErrorCode.InvalidParams, reason)
    data object NotFound : AttachmentError(WireErrorCode.NotFound, "Attachment is no longer available")

    companion object : ErrorType<AttachmentError>(AttachmentError::class, "attachments", WireErrorCode.InvalidParams, WireErrorCode.NotFound)
}

object AttachmentOperations : OperationFamily<AttachmentError>(AttachmentError, since = 9) {
    /** Never resent: every upload is stored under a new id, so a resend would attach the file twice. */
    val Upload = command("attachments.upload", UploadAttachmentParams.serializer(), Attachment.serializer(), Retry.Never, Device)
    val Get = query("attachments.get", AttachmentRef.serializer(), AttachmentData.serializer(), Device)
}
