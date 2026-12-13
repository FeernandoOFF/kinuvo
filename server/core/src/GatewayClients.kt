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
import kinuvo.protocol.surface.SurfaceError
import kinuvo.protocol.surface.UiCatalog
import kinuvo.protocol.voice.LiveCallAnswer
import kinuvo.protocol.voice.LiveCallParams
import kinuvo.protocol.voice.LivePeerParams
import kinuvo.protocol.voice.VoiceError
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.screens.Screens
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kinuvo.protocol.runtime.StreamEvents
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
 * Gateway callers (ADR 0053 step 4): their Device identity, presence and the Server's event families. Presence is held per SDK instance,
 * one per stream: it exists while the stream has a connection attached (*connected*), is *foreground* as the instance's
 * `client.presence` reports say (true until one says otherwise, as on the WebSocket), and watches a Session only in the foreground. A
 * Device watches when any of its instances does. Detaching, or the credential going invalid, drops the instance's state.
 */
internal class GatewayClients(private val host: GatewayHost, private val eventBuffer: Int = 256) {
    private val lock = Lock()
    private val instances = HashMap<Instance, Presence>()
    private val changes = Mutex()
    private val listeners = ConcurrentMutableSet<Listener>()

    private data class Instance(val credential: Credential, val stream: String)

    private class Presence(val deviceId: String?) : SessionLog.Subscriber {
        /** Connections holding it: a resumed stream re-attaches before its dropped connection's release runs. */
        var attachments = 0
        var foreground = true
        var viewing: SessionId? = null
        override fun offer(update: SessionUpdate) = false
        override val watching get() = foreground
    }

    private class Listener(val names: Set<String>, val management: Boolean, val channel: Channel<ServerEvent>)

    fun caller(credential: Credential, capabilities: Set<Capability>, stream: String? = null): Caller =
        GatewayCaller(credential, capabilities, host.auth.deviceOf(credential.value), stream?.let { Instance(credential, it) })

    /** Whether any gateway instance is watching. */
    val watching: Boolean get() = lock.withLock { instances.values.any { it.watching } }

    fun connectedDevices(): Set<String> = lock.withLock { instances.values.mapNotNullTo(HashSet()) { it.deviceId } }

    /** The presence of the instance holding [stream], for tests and diagnostics: foreground, and the Session it watches; null when not connected. */
    fun presence(credential: Credential, stream: String): Pair<Boolean, SessionId?>? =
        lock.withLock { instances[Instance(credential, stream)]?.let { it.foreground to it.viewing.takeIf { _ -> it.watching } } }

    /** Connects the instance holding [stream]. A cancelled attach leaves nothing connected. */
    @OptIn(ExperimentalAtomicApi::class)
    suspend fun attach(credential: Credential, stream: String): Attachment {
        val instance = Instance(credential, stream)
        val deviceId = host.auth.deviceOf(credential.value)
        val released = AtomicBoolean(false)
        var acquired: Presence? = null
        val attachment = Attachment {
            val holder = acquired
            if (holder != null && released.compareAndSet(expectedValue = false, newValue = true)) change { release(instance, holder) }
        }
        try {
            change {
                val (holder, fresh) = lock.withLock {
                    val existing = instances[instance]
                    (existing ?: Presence(deviceId).also { instances[instance] = it }).also { it.attachments++ } to (existing == null)
                }
                acquired = holder
                if (fresh) {
                    host.devicesChanged()
                    host.capabilitiesChanged()
                }
                fresh
            }
        } catch (e: Throwable) {
            attachment.detach()
            throw e
        }
        return attachment
    }

    /** Drops every instance whose credential is no longer valid; the Server calls it after each change to Devices or tokens. */
    suspend fun invalidate() {
        val stale = lock.withLock { instances.keys.filterNot { host.auth.valid(it.credential.value) } }
        stale.forEach { change { drop(it) } }
    }

    /** Lets go of one attachment of [holder]; the last one drops it, unless [instance] already holds another. */
    private suspend fun release(instance: Instance, holder: Presence): Boolean {
        val last = lock.withLock { --holder.attachments == 0 && instances[instance] === holder }
        return last && drop(instance, holder)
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

    private fun connected(instance: Instance?): Presence? = instance?.let { lock.withLock { instances[it] } }

    /**
     * Removes [instance], or only [expected] when given; true when it was watching. Catalogs go under [lock], which registering them
     * also holds, so none outlive their holder.
     */
    private suspend fun drop(instance: Instance, expected: Presence? = null): Boolean {
        val holder = lock.withLock {
            val current = instances[instance]?.takeIf { expected == null || it === expected } ?: return false
            instances.remove(instance)
            host.surfaces.disconnect(current)
            current
        }
        host.setViewing(holder, null)
        host.devicesChanged()
        return holder.watching.also { if (it) host.capabilitiesChanged() }
    }

    /** Runs one presence change to the end even if its caller is cancelled; [block] answers whether watching changed. */
    private suspend fun change(block: suspend () -> Boolean) {
        val watchingChanged = withContext(NonCancellable) { changes.withLock { block() } }
        if (watchingChanged) host.watchingChanged()
    }

    /** A caller over the gateway: the Device its token belongs to and that credential's presence; screens, voice and run events come later. */
    private inner class GatewayCaller(private val credential: Credential, override val capabilities: Set<Capability>, override val deviceId: String?,
        private val instance: Instance?) : Caller {
        private val token get() = credential.value
        override val linked = false
        override val browser = false
        override val subscriber = SessionLog.Subscriber { false }
        override val screens: Screens get() = unsupported()
        override val surfaceCatalogs: List<UiCatalog> get() = connected(instance)?.let(host.surfaces::forRun).orEmpty()
        override fun <T> offer(type: EventStream<T>, payload: T) = false
        override fun requireDevice(): String = requireNotNull(deviceId) { "This credential has no Device" }
        context(_: Raise<SurfaceError>)
        override fun setSurfaceCatalogs(catalogs: List<UiCatalog>) = lock.withLock {
            val holder = instance?.let(instances::get) ?: raise(SurfaceError.Invalid(NotConnected))
            host.surfaces.connect(holder, catalogs)
        }

        context(_: Raise<DeviceError>)
        override suspend fun presence(active: Boolean, viewing: SessionId?) {
            if (Capability.Device !in capabilities) return
            val holder = connected(instance) ?: raise(DeviceError.Invalid(NotConnected))
            change {
                val was = holder.watching
                holder.foreground = active
                holder.viewing = viewing
                // A holder dropped meanwhile has nothing left to mark.
                if (connected(instance) === holder) host.setViewing(holder, viewing.takeIf { holder.watching })
                (holder.watching != was).also { if (it) host.capabilitiesChanged() }
            }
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

private val NotConnected = "Send this with the ${StreamEvents.StreamHeader} header of a connected event stream"
