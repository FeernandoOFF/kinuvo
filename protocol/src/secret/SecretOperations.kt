package kinuvo.protocol.secret

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/**
 * A malformed token is `invalid_params`. Messages here never hold a token. Any other provider failure is `internal` with
 * only a trace id.
 */
sealed class SecretError(override val code: String, override val message: String) : OperationError {
    data class UnknownProvider(val scheme: String) : SecretError(WireErrorCode.NotFound, "No secret provider for $scheme:// references")
    /** The provider's CLI isn't installed, the Server has no keychain, the token can't be removed from `.env`, or it isn't connected. */
    data class Unavailable(val reason: String) : SecretError(WireErrorCode.Unavailable, reason)
    /** The provider's CLI turned the token down; the caller can paste another. */
    data class TokenRejected(val reason: String) : SecretError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<SecretError>("secrets", WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)
}

object SecretOperations : OperationFamily<SecretError>(SecretError, since = 9) {
    /** The Server's password managers for Secret references. */
    val Status = query("secrets.status", Unit.serializer(), ListSerializer(SecretProviderStatus.serializer()), Management)
    /** Never resent: a late resend would sign in again with an earlier token over a newer connect or a disconnect. */
    val Connect = command("secrets.connect", ConnectSecretsParams.serializer(), SecretProviderStatus.serializer(), Retry.Never, Management)
    /** Never resent: a late resend would sign out a token connected after it. */
    val Disconnect = command("secrets.disconnect", SecretProviderRef.serializer(), SecretProviderStatus.serializer(), Retry.Never, Management)
    /** Vault, item or field names for picking a reference; never values. */
    val Browse = query("secrets.browse", BrowseSecretsParams.serializer(), ListSerializer(SecretEntry.serializer()), Management)
    /** Forgets cached secret values, so the next use reads them again; a resend only forgets them once more. */
    val Refresh = command("secrets.refresh", Unit.serializer(), Unit.serializer(), Retry.Idempotent, Management)
}
