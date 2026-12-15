package kinuvo.protocol.provider

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.model.CustomEndpointParams
import kinuvo.protocol.model.DeviceCode
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.model.ModelsCatalog
import kinuvo.protocol.model.ModelsParams
import kinuvo.protocol.model.ProviderInfo
import kinuvo.protocol.model.ProviderModelRef
import kinuvo.protocol.model.ProviderRef
import kinuvo.protocol.model.ProviderSignInCompleteParams
import kinuvo.protocol.model.ProviderSignInParams
import kinuvo.protocol.model.SetProviderApiKeyParams
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kinuvo.protocol.usage.Usage as UsageValue

/** Where a provider's own failure, such as a refused sign-in or a bad endpoint, has a message for the user, it is [Invalid], [Conflict] or [Failed] with that message. */
sealed class ProviderError(override val code: String, override val message: String) : OperationError {
    data class NoProvider(val id: String) : ProviderError(WireErrorCode.NotFound, "No model provider '$id'")
    data object NoCustomEndpoints : ProviderError(WireErrorCode.Unavailable, "Custom providers are unavailable on this Server")
    /** Malformed params, or a request the provider doesn't support, such as signing in to one that needs no sign-in; [reason] is worded for the user. */
    data class Invalid(val reason: String) : ProviderError(WireErrorCode.InvalidParams, reason)
    /** The provider's state refuses the request, such as a download already running; [reason] is worded for the user. */
    data class Conflict(val reason: String) : ProviderError(WireErrorCode.Conflict, reason)
    /** The provider or its service couldn't complete the request; [reason] is worded for the user. */
    data class Failed(val reason: String) : ProviderError(WireErrorCode.Unavailable, reason)

    companion object : ErrorType<ProviderError>(ProviderError::class, "providers", WireErrorCode.NotFound, WireErrorCode.Unavailable, WireErrorCode.InvalidParams, WireErrorCode.Conflict)
}

object ProviderOperations : OperationFamily<ProviderError>(ProviderError, since = 9) {
    val Models = query("models.list", ModelsParams.serializer(), ModelsCatalog.serializer(), Device)
    val List = query("providers.list", Unit.serializer(), ListSerializer(ProviderInfo.serializer()), Management)
    /** Carries the endpoint's API key. */
    val DiscoverEndpoint = query("providers.discoverEndpoint", CustomEndpointParams.serializer(), ListSerializer(ModelInfo.serializer()), Management, sensitive = true)
    /** Carries the endpoint's API key. Never resent: the id is taken once the first landed, so a resend is refused. */
    val SaveEndpoint = command("providers.saveEndpoint", CustomEndpointParams.serializer(), ProviderRef.serializer(), Retry.Never, Management, sensitive = true)
    /** Starts signing in; the Server finishes it in the background and sends `providers.changed`. Never resent: it restarts a sign-in already under way. */
    val SignIn = command("providers.signIn", ProviderSignInParams.serializer(), String.serializer(), Retry.Never, Management)
    val SignInCancel = command("providers.signInCancel", ProviderRef.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    /** Carries the sign-in's callback URL, a single-use code. Never resent: once the first landed, the code is spent. */
    val SignInComplete = command("providers.signInComplete", ProviderSignInCompleteParams.serializer(), Unit.serializer(), Retry.Never, Management, sensitive = true)
    /** Starts a device-code sign-in. Never resent: it replaces the sign-in under way with a new code. */
    val Login = command("providers.login", ProviderRef.serializer(), DeviceCode.serializer(), Retry.Never, Management)
    /** Carries the API key, a secret. An empty value removes the saved key. */
    val ApiKey = command("providers.apiKey", SetProviderApiKeyParams.serializer(), Unit.serializer(), Retry.Idempotent, Management, sensitive = true)
    /** Never resent: a provider with more than one sign-in drops one per logout. */
    val Logout = command("providers.logout", ProviderRef.serializer(), Unit.serializer(), Retry.Never, Management)
    /** Starts downloading a model to the Server; progress and the result follow in `providers.changed`. Never resent: a second one is refused while the first runs, and would start again once it finished. */
    val Download = command("providers.download", ProviderModelRef.serializer(), Unit.serializer(), Retry.Never, Management)
    val CancelDownload = command("providers.cancelDownload", ProviderRef.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val RemoveModel = command("providers.removeModel", ProviderModelRef.serializer(), Unit.serializer(), Retry.Idempotent, Management)
    val ImageModel = query("models.image", Unit.serializer(), ProviderModelRef.serializer().nullable, Management)
    val SaveImageModel = command("models.saveImage", ProviderModelRef.serializer().nullable, ProviderModelRef.serializer().nullable, Retry.Idempotent, Management)
    val Usage = event("usage", UsageValue.serializer(), Device)
    val ProvidersChanged = event("providers.changed", ListSerializer(ProviderInfo.serializer()), Device)
}
