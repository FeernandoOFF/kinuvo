package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import co.touchlab.stately.collections.ConcurrentMutableSet
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kinuvo.protocol.EventStream
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.PairedDeviceInfo
import kinuvo.protocol.execution.ExecutionError
import kinuvo.protocol.execution.RemoteExecutionCall
import kinuvo.protocol.execution.RemoteExecutionResult
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.push.PushSubscription
import kinuvo.protocol.runtime.Attachment
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionUpdate
import kinuvo.protocol.surface.UiCatalog
import kinuvo.protocol.voice.LiveCallAnswer
import kinuvo.protocol.voice.LiveCallParams
import kinuvo.protocol.voice.LivePeerParams
import kinuvo.protocol.voice.VoiceError
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.screens.Screens
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

/** What gateway callers need from the Server around them. */
internal interface GatewayHost {
    val auth: PeerRegistry
    /** Marks [holder] as watching [sessionId], or nothing when null. */
    suspend fun setViewing(holder: SessionLog.Subscriber, sessionId: SessionId?)
    val surfaces: SurfaceCatalogs
    /** Devices with a WebSocket connection or an attached gateway stream. */
    fun connectedDevices(): Set<String>
    /** Ends every WebSocket connection of Device [id]; gateway streams end by their credential. */
    fun disconnect(id: String)
    fun devicesChanged()
    fun capabilitiesChanged()
    /** A gateway holder stopped or started watching; a foreground-only Server stops runs nobody watches. */
    suspend fun watchingChanged()
}

/**
 * Gateway callers by credential (ADR 0053 step 4): their Device identity, presence and the Server's event families. Presence is held
 * per credential: *connected* while a stream connection is attached, *foreground* as `client.presence` reports it (true until it says
 * otherwise, as on the WebSocket), *watching* a Session only while both hold. The last connection ending drops it all.
 */
internal class GatewayClients(private val host: GatewayHost, private val eventBuffer: Int = 256) {
    private val lock = Lock()
    private val holders = HashMap<Credential, Presence>()
    private val changes = Mutex()
    private val listeners = ConcurrentMutableSet<Listener>()

    private class Presence(val deviceId: String?) : SessionLog.Subscriber {
        var connections = 0
        var foreground = true
        var viewing: SessionId? = null
        override fun offer(update: SessionUpdate) = false
        override val watching get() = connections > 0 && foreground
    }

    private class Listener(val names: Set<String>, val management: Boolean, val channel: Channel<ServerEvent>)

    fun caller(credential: Credential, capabilities: Set<Capability>): Caller = GatewayCaller(credential, capabilities, host.auth.deviceOf(credential.value))

    /** Whether any gateway holder is watching. */
    val watching: Boolean get() = lock.withLock { holders.values.any { it.watching } }

    fun connectedDevices(): Set<String> = lock.withLock { holders.values.filter { it.connections > 0 }.mapNotNullTo(HashSet()) { it.deviceId } }

    /** The presence of [credential], for tests and diagnostics: connected, foreground and the Session it watches. */
    fun presence(credential: Credential): Triple<Boolean, Boolean, SessionId?>? =
        lock.withLock { holders[credential]?.let { Triple(it.connections > 0, it.foreground, it.viewing.takeIf { _ -> it.watching }) } }

    @OptIn(ExperimentalAtomicApi::class)
    suspend fun attach(credential: Credential): Attachment {
        val deviceId = host.auth.deviceOf(credential.value)
        update(credential, deviceId) { connections++ }
        val released = AtomicBoolean(false)
        return Attachment { if (released.compareAndSet(expectedValue = false, newValue = true)) update(credential, deviceId) { connections-- } }
    }

    /** Sends [payload] of event [name] to every listener for it; one that can't take it fails, so its stream starts over. */
    fun publish(name: String, payload: JsonElement, managementOnly: Boolean) {
        val event = ServerEvent(name, payload)
        listeners.block { it.toList() }.filter { name in it.names && (!managementOnly || it.management) }.forEach {
            if (it.channel.trySend(event).isFailure) it.channel.close(IllegalStateException("The event stream fell behind"))
        }
    }

    /** Listens from now on, so a stream that opened it misses nothing after its opening. */
    fun events(names: Set<String>, management: Boolean): Flow<ServerEvent> {
        val listener = Listener(names, management, Channel(eventBuffer))
        listeners.add(listener)
        return listener.channel.consumeAsFlow().onCompletion { listeners.remove(listener) }
    }

    private fun catalogs(credential: Credential, deviceId: String?): Presence =
        lock.withLock { holders.getOrPut(credential) { Presence(deviceId) } }

    private suspend fun update(credential: Credential, deviceId: String?, change: Presence.() -> Unit) {
        val watchingChanged = changes.withLock {
            var wasWatching = false
            var wasConnected = false
            val holder = lock.withLock {
                holders.getOrPut(credential) { Presence(deviceId) }.also { holder ->
                    wasWatching = holder.watching
                    wasConnected = holder.connections > 0
                    holder.change()
                    if (wasConnected && holder.connections == 0) holders.remove(credential)
                }
            }
            host.setViewing(holder, holder.viewing.takeIf { holder.watching })
            val connected = holder.connections > 0
            if (connected != wasConnected) {
                if (!connected) host.surfaces.disconnect(holder)
                host.devicesChanged()
            }
            (holder.watching != wasWatching).also { if (it) host.capabilitiesChanged() }
        }
        if (watchingChanged) host.watchingChanged()
    }

    /** A caller over the gateway: the Device its token belongs to and that credential's presence; screens, voice and run events come later. */
    private inner class GatewayCaller(private val credential: Credential, override val capabilities: Set<Capability>, override val deviceId: String?) : Caller {
        private val token get() = credential.value
        override val linked = false
        override val browser = false
        override val subscriber = SessionLog.Subscriber { false }
        override val screens: Screens get() = unsupported()
        override val surfaceCatalogs: List<UiCatalog> get() = host.surfaces.forRun(catalogs(credential, deviceId))
        override fun <T> offer(type: EventStream<T>, payload: T) = false
        override fun requireDevice(): String = requireNotNull(deviceId) { "This credential has no Device" }
        override fun setSurfaceCatalogs(catalogs: List<UiCatalog>) = host.surfaces.connect(catalogs(credential, deviceId), catalogs)

        override suspend fun presence(active: Boolean, viewing: SessionId?) {
            if (Capability.Device !in capabilities) return
            update(credential, deviceId) { foreground = active; this.viewing = viewing }
        }

        override suspend fun setDeviceTools(tools: Set<DeviceToolKind>) {
            host.auth.setTools(token, tools)
            host.capabilitiesChanged()
            host.devicesChanged()
        }

        context(_: Raise<DeviceError>)
        override suspend fun setPush(subscription: PushSubscription?) {
            ensure(subscription == null || subscription.endpoint.startsWith("https://")) { DeviceError.Invalid("Push endpoints must use HTTPS") }
            host.auth.setPush(token, subscription)
            host.devicesChanged()
        }

        override fun pairedDevices(): List<PairedDeviceInfo> {
            val connected = host.connectedDevices()
            return host.auth.paired(token).map { it.copy(connected = it.id in connected) }
        }

        context(_: Raise<DeviceError>)
        override suspend fun revokeDevice(id: String, requestId: String) {
            if (!management && deviceId != id) raise(DeviceError.ManagementRequired)
            if (!host.auth.revoke(id)) raise(DeviceError.NotFound(id))
            host.disconnect(id)
            host.devicesChanged()
        }

        context(_: Raise<DeviceError>)
        override suspend fun rotateToken(): String {
            val replacement = host.auth.rotate(token)
            deviceId?.let(host::disconnect)
            return replacement
        }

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
}
