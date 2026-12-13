package kinuvo.server

import arrow.core.raise.Raise
import kinuvo.protocol.EventStream
import kinuvo.protocol.Frame
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.PairedDeviceInfo
import kinuvo.protocol.execution.ExecutionError
import kinuvo.protocol.execution.RemoteExecutionCall
import kinuvo.protocol.execution.RemoteExecutionResult
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.push.PushSubscription
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.surface.UiCatalog
import kinuvo.protocol.voice.LiveCallAnswer
import kinuvo.protocol.voice.LiveCallParams
import kinuvo.protocol.voice.LivePeerParams
import kinuvo.protocol.voice.VoiceError
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.screens.Screens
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
    override val epoch: String,
    private val validationInterval: Duration,
    private val requestIds: () -> String,
) : OperationRuntime {
    override val catalog get() = Catalog.descriptors

    override suspend fun capabilities(credential: Credential) = credential.value.takeIf(auth::valid)?.let(auth::capabilities)

    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential): Outcome<JsonElement> {
        val caller = caller(credential) ?: return Unauthenticated
        val id = requestIds()
        val response = routes.dispatch(Call(services(), caller, id), Frame.Request(id, operation, params))
        return if (response.ok) Outcome.Ok(response.payload) else Outcome.Failed(response.error ?: WireError(WireErrorCode.Internal, "The Server failed"))
    }

    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> {
        val caller = caller(credential) ?: return Unauthenticated
        return routes.open(Call(services(), caller, requestIds()), operation, params)
    }

    override suspend fun awaitInvalid(credential: Credential) {
        val granted = auth.capabilities(credential.value)
        fun invalid() = !auth.valid(credential.value) || auth.capabilities(credential.value) != granted
        while (!invalid()) withTimeoutOrNull(validationInterval) { auth.credentialChanges.onSubscription { emit(Unit) }.first { invalid() } }
    }

    private suspend fun caller(credential: Credential) = capabilities(credential)?.let(::GatewayCaller)

    private companion object {
        val Unauthenticated = Outcome.Failed(WireError(WireErrorCode.Unauthenticated, "Invalid or expired Device credential"))
    }
}

/** A caller over a stateless gateway: its capabilities only, no connection state. Connection-bound operations aren't served yet. */
private class GatewayCaller(override val capabilities: Set<Capability>) : Caller {
    override val linked = false
    override val browser = false
    override val deviceId: String? = null
    override val subscriber = SessionLog.Subscriber { false }
    override val screens: Screens get() = unsupported()
    override val surfaceCatalogs = emptyList<UiCatalog>()
    override fun <T> offer(type: EventStream<T>, payload: T) = false
    override fun requireDevice(): String = unsupported()
    override fun setSurfaceCatalogs(catalogs: List<UiCatalog>) = unsupported()
    override suspend fun presence(active: Boolean, viewing: SessionId?) = unsupported()
    override suspend fun setDeviceTools(tools: Set<DeviceToolKind>) = unsupported()
    context(_: Raise<DeviceError>)
    override suspend fun setPush(subscription: PushSubscription?) = unsupported()
    override fun pairedDevices(): List<PairedDeviceInfo> = unsupported()
    context(_: Raise<DeviceError>)
    override suspend fun revokeDevice(id: String, requestId: String) = unsupported()
    context(_: Raise<DeviceError>)
    override suspend fun rotateToken(): String = unsupported()
    override fun unwatchScreen(id: String) = unsupported()
    context(_: Raise<VoiceError>)
    override suspend fun startLiveCall(params: LiveCallParams): LiveCallAnswer = unsupported()
    override suspend fun liveCallPeer(params: LivePeerParams) = unsupported()
    override suspend fun pauseLiveCall(callId: String) = unsupported()
    override suspend fun resumeLiveCall(callId: String) = unsupported()
    override suspend fun endLiveCall(callId: String) = unsupported()
    context(_: Raise<ExecutionError>)
    override suspend fun remoteExecution(call: RemoteExecutionCall): RemoteExecutionResult = unsupported()

    private fun unsupported(): Nothing = error("This operation is not served over the HTTP gateway yet")
}
