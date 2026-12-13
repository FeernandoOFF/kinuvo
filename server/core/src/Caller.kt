package kinuvo.server

import kinuvo.protocol.agent.AgentError
import arrow.core.raise.Raise
import kinuvo.protocol.EventStream
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.PairedDeviceInfo
import kinuvo.protocol.execution.ExecutionError
import kinuvo.protocol.execution.RemoteExecutionCall
import kinuvo.protocol.execution.RemoteExecutionResult
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.push.PushSubscription
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.surface.SurfaceError
import kinuvo.protocol.surface.UiCatalog
import kinuvo.protocol.voice.LiveCallAnswer
import kinuvo.protocol.voice.LiveCallParams
import kinuvo.protocol.voice.LivePeerParams
import kinuvo.protocol.voice.VoiceError
import kinuvo.server.screens.Screens

/** The connection a request arrived on: its credential, subscriptions and per-connection state. */
interface Caller {
    /** What this connection's credential grants. */
    val capabilities: Set<Capability>
    val management: Boolean get() = Capability.Management in capabilities
    val linked: Boolean
    val browser: Boolean
    val deviceId: String?
    val subscriber: SessionLog.Subscriber
    /** Whether [subscriber] can deliver Session updates; a gateway call that names no stream can't. */
    val subscribes: Boolean get() = true
    /** Whether this connection reads Session entry types it doesn't know; see [kinuvo.protocol.connection.ConnectParams]. */
    val tolerantEntries: Boolean get() = true
    val screens: Screens

    /** The Surface catalogs this connection renders, for runs it starts. */
    val surfaceCatalogs: List<UiCatalog>

    /** Sends this connection an event; false when it can no longer take one. */
    fun <T> offer(type: EventStream<T>, payload: T): Boolean
    fun requireDevice(): String
    context(_: Raise<SurfaceError>)
    fun setSurfaceCatalogs(catalogs: List<UiCatalog>)
    context(_: Raise<DeviceError>)
    suspend fun presence(active: Boolean, viewing: SessionId?)
    suspend fun setDeviceTools(tools: Set<DeviceToolKind>)
    context(_: Raise<DeviceError>)
    suspend fun setPush(subscription: PushSubscription?)
    fun pairedDevices(): List<PairedDeviceInfo>
    context(_: Raise<DeviceError>)
    suspend fun revokeDevice(id: String, requestId: String)
    context(_: Raise<DeviceError>)
    suspend fun rotateToken(): String
    fun unwatchScreen(id: String)
    context(_: Raise<VoiceError>)
    suspend fun startLiveCall(params: LiveCallParams): LiveCallAnswer
    suspend fun liveCallPeer(params: LivePeerParams)
    suspend fun pauseLiveCall(callId: String)
    suspend fun resumeLiveCall(callId: String)
    suspend fun endLiveCall(callId: String)
    context(_: Raise<ExecutionError>)
    suspend fun remoteExecution(call: RemoteExecutionCall): RemoteExecutionResult
}
