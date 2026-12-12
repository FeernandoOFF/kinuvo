package kinuvo.protocol.service

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry

sealed class ServiceError(override val code: String, override val message: String) : OperationError {
    /** Settings the provider turned down, such as options without a provider; [reason] is worded for the user. */
    data class Invalid(val reason: String) : ServiceError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<ServiceError>(ServiceError::class, "services", WireErrorCode.InvalidParams)
}

object ServiceOperations : OperationFamily<ServiceError>(ServiceError, since = 9) {
    val Settings = query("service.settings", ServiceRef.serializer(), ServiceSetup.serializer(), Management)
    /** Saves the same settings again on a resend. */
    val Save = command("service.save", SaveServiceParams.serializer(), ServiceSetup.serializer(), Retry.Idempotent, Management, sensitive = true)
    /** Never resent: it sends a real notification or search. */
    val Test = command("service.test", TestServiceParams.serializer(), ServiceTestResult.serializer(), Retry.Never, Management, sensitive = true)
}
