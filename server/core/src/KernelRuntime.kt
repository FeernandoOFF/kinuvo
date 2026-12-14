package kinuvo.server

import kinuvo.protocol.Frame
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
import kinuvo.server.devices.PeerRegistry
import kotlin.time.Duration
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement

/**
 * The kernel's side of [OperationRuntime]: every call goes through the route table, which checks the operation's declared
 * capabilities against the token record of the credential, so authorisation stays in one place. `server/host` takes this over
 * (ADR 0051).
 */
internal class KernelRuntime(
    private val routes: Routes,
    private val services: () -> ServerServices,
    private val auth: PeerRegistry,
    private val gateway: GatewayClients,
    override val epoch: String,
    private val validationInterval: Duration,
    private val requestIds: () -> String,
) : OperationRuntime {
    override val catalog get() = Catalog.descriptors

    override suspend fun capabilities(credential: Credential) = credential.value.takeIf(auth::valid)?.let(auth::capabilities)

    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential) = invoke(operation, params, credential, null, null)

    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String?): Outcome<JsonElement> {
        val caller = caller(credential, stream) ?: return Unauthenticated
        // As on the WebSocket, cancelling a voice request is answered here and never reaches the route table.
        if (operation == VoiceOperations.Cancel.name) return cancelVoice(caller, params, credential, stream)
        suspend fun dispatch(): Outcome<JsonElement> {
            val id = requestIds()
            val response = routes.dispatch(Call(services(), caller, id), Frame.Request(id, operation, params))
            return if (response.ok) Outcome.Ok(response.payload) else Outcome.Failed(response.error ?: WireError(WireErrorCode.Internal, "The Server failed"))
        }
        val voice = operation == VoiceOperations.Transcribe.name || operation == VoiceOperations.Synthesize.name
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
        gateway.cancelVoice(credential, stream, cancel.requestId)
        return Outcome.Ok(ProtocolJson.encodeToJsonElement(VoiceOperations.Cancel.result, Unit))
    }

    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> {
        val caller = caller(credential) ?: return Unauthenticated
        return routes.open(Call(services(), caller, requestIds()), operation, params)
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
        val granted = auth.capabilities(credential.value)
        fun invalid() = !auth.valid(credential.value) || auth.capabilities(credential.value) != granted
        while (!invalid()) withTimeoutOrNull(validationInterval) { auth.credentialChanges.onSubscription { emit(Unit) }.first { invalid() } }
    }

    private suspend fun caller(credential: Credential, stream: String? = null) = capabilities(credential)?.let { gateway.caller(credential, it, stream) }

    private companion object {
        val Unauthenticated = Outcome.Failed(WireError(WireErrorCode.Unauthenticated, "Invalid or expired Device credential"))
    }
}
