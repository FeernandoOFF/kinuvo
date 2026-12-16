package kinuvo.server

import kinuvo.protocol.connection.*
import kinuvo.protocol.runtime.GatewayLimits
import kinuvo.protocol.runtime.BootstrapRuntime
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.voice.VoiceOperations
import kotlinx.coroutines.CancellationException
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.runtime.Attachment
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.runtime.ViewUpdate
import kotlin.time.Duration
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonElement

/**
 * The kernel's side of [OperationRuntime]: every call goes through the route table, which checks the operation's declared
 * capabilities against the token record of the credential, so authorisation stays in one place. `server/host` takes this over
 * (ADR 0051).
 */
internal class KernelRuntime(
    private val routes: Routes,
    private val services: () -> ServerServices,
    private val gateway: GatewayClients,
    override val epoch: String,
    private val validationInterval: Duration,
    override val limits: GatewayLimits,
    private val credentials: GatewayCredentials,
    private val bootstrapDevice: suspend (BootstrapParams, Credential?, String?) -> Outcome<BootstrapResult>,
    private val description: (Credential, Set<Capability>) -> ConnectionDescription,
    private val requestIds: () -> String,
) : OperationRuntime, BootstrapRuntime {
    override val catalog get() = Catalog.descriptors

    override suspend fun capabilities(credential: Credential) = credentials.capabilities(credential)

    override suspend fun bootstrap(params: BootstrapParams, credential: Credential?, peer: String?): Outcome<BootstrapResult> =
        if (params.catalogMajor != CatalogVersion.Current) Mismatch else bootstrapDevice(params, credential, peer)

    override suspend fun describe(credential: Credential, catalogMajor: Int): Outcome<ConnectionDescription> {
        val granted = capabilities(credential) ?: return Unauthenticated
        return if (catalogMajor != CatalogVersion.Current) Mismatch else Outcome.Ok(description(credential, granted))
    }

    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential) = invoke(operation, params, credential, null, null)

    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String?): Outcome<JsonElement> {
        val caller = caller(credential, stream) ?: return Unauthenticated
        if (operation == VoiceOperations.Cancel.name) return cancelVoice(caller, params, credential, stream)
        suspend fun dispatch(): Outcome<JsonElement> {
            val id = requestIds()
            return routes.dispatch(Call(services(), caller, id), operation, params)
        }
        val voice = operation == VoiceOperations.Transcribe.name || operation == VoiceOperations.Synthesize.name
        if (voice && request != null && request.length > MaxVoiceRequestId) return Outcome.Failed(oversizedVoiceRequestId)
        suspend fun run() = when {
            voice -> gateway.voiceRequest(credential, stream, request, ::dispatch)
            operation == ScreenOperations.Ack.name -> gateway.screenAck(credential, stream, ::dispatch)
            else -> dispatch()
        }
        return if (routes.ordered(operation)) gateway.ordered(caller.deviceId ?: credential.value) { run() } else run()
    }

    private suspend fun cancelVoice(caller: Caller, params: JsonElement, credential: Credential, stream: String?): Outcome<JsonElement> {
        refusal(caller.capabilities, VoiceOperations.Cancel.name, Requirement.of(VoiceOperations.Cancel.capabilities))?.let { return Outcome.Failed(it.toWireError()) }
        val cancel = try {
            ProtocolJson.decodeFromJsonElement(VoiceOperations.Cancel.params, params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Outcome.Failed(WireError(WireErrorCode.InvalidParams, "Invalid params for ${VoiceOperations.Cancel.name}"))
        }
        if (cancel.requestId.length > MaxVoiceRequestId) return Outcome.Failed(oversizedVoiceRequestId)
        gateway.cancelVoice(credential, stream, cancel.requestId)
        return Outcome.Ok(ProtocolJson.encodeToJsonElement(VoiceOperations.Cancel.result, Unit))
    }

    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> {
        val caller = caller(credential) ?: return Unauthenticated
        val opened = routes.open(Call(services(), caller, requestIds()), operation, params)
        if (!caller.linked || opened !is Outcome.Ok) return opened
        return Outcome.Ok(channelFlow {
            val collecting = launch { opened.value.collect { send(it) } }
            awaitInvalid(credential)
            collecting.cancel()
            throw ServerException(AccessError.LinkRestricted)
        })
    }

    override suspend fun events(names: Set<String>, credential: Credential, stream: String): Outcome<Flow<ServerEvent>> {
        val granted = capabilities(credential) ?: return Unauthenticated
        return Outcome.Ok(gateway.events(names, Capability.Management in granted, credential, stream))
    }

    override suspend fun answer(call: String, answer: DeviceCallAnswer, credential: Credential, stream: String?): Outcome<Unit> =
        if (capabilities(credential) == null) Unauthenticated else gateway.answer(call, answer, credential, stream)

    override suspend fun attach(credential: Credential, stream: String): Attachment =
        if (capabilities(credential) == null) Attachment {} else gateway.attach(credential, stream)

    override suspend fun awaitInvalid(credential: Credential) {
        val revision = credentials.revision(credential) ?: return
        fun invalid() = credentials.revision(credential) != revision
        while (!invalid()) withTimeoutOrNull(validationInterval) { credentials.changes.first { invalid() } }
    }

    private suspend fun caller(credential: Credential, stream: String? = null) = capabilities(credential)?.let { gateway.caller(credential, it, stream) }

    private companion object {
        val Mismatch = Outcome.Failed(WireError(WireErrorCode.ProtocolMismatch, "Incompatible catalog major", JsonPrimitive(CatalogVersion.Current)))
        val Unauthenticated = Outcome.Failed(WireError(WireErrorCode.Unauthenticated, "Invalid or expired credential"))
    }
}

private const val MaxVoiceRequestId = 256
private val oversizedVoiceRequestId = WireError(WireErrorCode.InvalidParams, "A voice request id is at most $MaxVoiceRequestId characters")
