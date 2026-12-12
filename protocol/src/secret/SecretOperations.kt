package kinuvo.protocol.secret

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** Why a provider refuses; the [text] is fixed, so nothing a provider or its CLI printed reaches a client. */
enum class SecretRefusal(val text: String) {
    CliMissing("The provider's command line tool isn't installed on the Server"),
    NoKeychain("This Server has no keychain; set the token in the Server home's .env file instead"),
    HeldInEnv("The token is set in the Server home's .env file; remove it there to disconnect"),
    NotConnected("The provider isn't connected; connect it with an access token"),
    InvalidToken("Paste the access token the provider gave you, with no spaces or control characters"),
    TokenRejected("The provider turned down this token; check it and paste it again"),
    CheckFailed("The provider couldn't check the token; try again later"),
}

/**
 * A malformed token is `invalid_params`. Messages here are fixed and never hold a token. Any other provider failure is
 * `internal` with only a trace id.
 */
sealed class SecretError(override val code: String, override val message: String) : OperationError {
    data class UnknownProvider(val scheme: String) : SecretError(WireErrorCode.NotFound, "No secret provider for $scheme:// references")
    /** The provider can't do it for a reason the caller can act on, e.g. its CLI isn't installed or it isn't connected. */
    data class Unavailable(val refusal: SecretRefusal) : SecretError(WireErrorCode.Unavailable, refusal.text)
    /** The provider's CLI turned the token down; the caller can paste another. */
    /** What was pasted can't be a token, so it was never sent to the provider. */
    data object InvalidToken : SecretError(WireErrorCode.InvalidParams, SecretRefusal.InvalidToken.text)
    data object TokenRejected : SecretError(WireErrorCode.InvalidParams, SecretRefusal.TokenRejected.text)

    companion object : ErrorType<SecretError>(SecretError::class, "secrets", WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.InvalidParams)
}

object SecretOperations : OperationFamily<SecretError>(SecretError, since = 9) {
    /** The Server's password managers for Secret references. */
    val Status = query("secrets.status", Unit.serializer(), ListSerializer(SecretProviderStatus.serializer()), Management)
    /** Never resent: a late resend would sign in again with an earlier token over a newer connect or a disconnect. */
    val Connect = command("secrets.connect", ConnectSecretsParams.serializer(), SecretProviderStatus.serializer(), Retry.Never, Management, sensitive = true)
    /** Never resent: a late resend would sign out a token connected after it. */
    val Disconnect = command("secrets.disconnect", SecretProviderRef.serializer(), SecretProviderStatus.serializer(), Retry.Never, Management)
    /** Vault, item or field names for picking a reference; never values. */
    val Browse = query("secrets.browse", BrowseSecretsParams.serializer(), ListSerializer(SecretEntry.serializer()), Management)
    /** Forgets cached secret values, so the next use reads them again; a resend only forgets them once more. */
    val Refresh = command("secrets.refresh", Unit.serializer(), Unit.serializer(), Retry.Idempotent, Management)
}
