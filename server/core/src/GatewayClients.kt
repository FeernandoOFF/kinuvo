package kinuvo.server

import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.screen.ScreenOperations
import kinuvo.protocol.operation.Event
import arrow.core.getOrElse
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.computer.ComputerOperations
import kinuvo.protocol.computer.ComputerRequest
import kinuvo.protocol.computer.ComputerResult
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.device.DeviceToolRequest
import kinuvo.protocol.device.DeviceToolResult
import kinuvo.protocol.operation.DeviceCall
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.DeviceCall as RuntimeDeviceCall
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kinuvo.protocol.device.DeviceError
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.PairedDeviceInfo
import kinuvo.protocol.execution.ExecutionError
import kinuvo.protocol.execution.RemoteExecutionCall
import kinuvo.protocol.execution.RemoteExecutionResult
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.push.PushSubscription
import kinuvo.protocol.runtime.Attachment
import kinuvo.protocol.runtime.CredentialMode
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
import kinuvo.protocol.screen.ScreenFrame
import kinuvo.protocol.screen.ScreenStatus
import kinuvo.protocol.screen.ScreenStreamStatus
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kinuvo.protocol.voice.LiveCallUpdate
import kinuvo.protocol.voice.VoiceOperations
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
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
    fun granted(credential: Credential): Set<Capability>? = if (auth.valid(credential.value)) auth.capabilities(credential.value) else null
    context(_: Raise<ExecutionError>)
    suspend fun remoteExecution(token: String, call: RemoteExecutionCall): RemoteExecutionResult = error("Remote execution unavailable")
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
    /** Ends every Session subscription of [subscriber]. */
    suspend fun unsubscribe(subscriber: SessionLog.Subscriber)
    /** Makes [read] and [act] Device [id]'s receiver of Device calls, replacing any other. */
    fun connectDevice(id: String, tools: Set<DeviceToolKind>, active: Boolean, read: DeviceRead, act: ComputerAct)
    /** Removes [read] and [act] as Device [id]'s receiver, if they still are. */
    fun disconnectDevice(id: String, read: DeviceRead, act: ComputerAct)
    /** Starts a live call in [scope], sending its updates through [emit]; [attach] receives it before it runs, false when its holder is gone. */
    context(_: Raise<VoiceError>)
    suspend fun startLiveCall(params: LiveCallParams, scope: CoroutineScope, emit: (LiveCallUpdate) -> Boolean, attach: (LiveCallSession) -> Boolean): LiveCallAnswer
    /** Screen subscriptions and control claims for one stream, or, when not [watchable], for a call without one. */
    fun screens(scope: CoroutineScope, device: () -> String, emit: (ScreenFrame) -> Unit, status: (ScreenStreamStatus) -> Unit, watchable: Boolean): Screens
}

internal typealias DeviceRead = suspend (DeviceToolRequest) -> DeviceToolResult
internal typealias ComputerAct = suspend (ComputerRequest) -> ComputerResult

/**
 * Gateway callers (ADR 0053 step 4): their Device identity, presence and the Server's event families. Presence is held per SDK instance,
 * one per stream: it exists while the stream has a connection attached (*connected*), is *foreground* as the instance's
 * `client.presence` reports say (true until one says otherwise, as on the WebSocket), and watches a Session only in the foreground. A
 * Device watches when any of its instances does. Detaching, or the credential going invalid, drops the instance's state.
 */
internal class GatewayClients(
    private val host: GatewayHost,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val ids: () -> String,
    private val eventBuffer: Int = 256,
    private val callTimeout: Duration = 60.seconds,
    private val security: ConnectionSecurity = ConnectionSecurity(),
) {
    private val lock = Lock()
    private val instances = HashMap<Instance, Presence>()
    private val streams = HashMap<Instance, Listener>()
    /** Each Device's elected stream: the one that last declared its tools with `device.tools`. */
    private val elected = HashMap<String, Elected>()
    private val pending = HashMap<String, Pending>()
    private var generations = 0L
    private val changes = Mutex()
    private val ordering = HashMap<String, Mutex>()

    private data class Instance(val credential: Credential, val stream: String)

    private class Presence(val deviceId: String?) : SessionLog.Subscriber {
        /** Connections holding it: a resumed stream re-attaches before its dropped connection's release runs. */
        var attachments = 0
        var foreground = true
        var viewing: SessionId? = null
        var election: Election? = null
        override fun offer(update: SessionUpdate) = false
        override val watching get() = foreground
    }

    /** A Device's receiving stream at [generation], with the receivers it registered. */
    private class Election(val deviceId: String, val generation: Long, val tools: Set<DeviceToolKind>, val read: DeviceRead, val act: ComputerAct)

    private data class Elected(val instance: Instance, val generation: Long)
    private class Pending(val instance: Instance, val deviceId: String, val generation: Long, val deadline: Long, val answer: CompletableDeferred<DeviceCallAnswer>)

    /** One stream's outbox, and the subscriber its Session subscriptions deliver to. */
    private inner class Listener(val instance: Instance, val names: Set<String>, val management: Boolean, val channel: Channel<ServerEvent>) : SessionLog.Subscriber {
        override fun offer(update: SessionUpdate) =
            send(ServerEvent(SessionOperations.Updates.name, ProtocolJson.encodeToJsonElement(SessionUpdate.serializer(), update.forCaller(management, tolerantEntries = true))))
        override val watching get() = lock.withLock { instances[instance]?.watching } == true

        /** Where the stream's live call and voice requests run; it ends with the stream. */
        val deviceId = host.auth.deviceOf(instance.credential.value)
        val work = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        @Volatile var liveCall: LiveCallSession? = null
        @Volatile var voiceSessionId: SessionId? = null
        val voiceRequests = HashMap<String, Job>()
        val cancelledVoice = LinkedHashSet<String>()
        private var screens: Screens? = null
        private var ended = false
        private var window = now()
        private var acks = 0
        private var refused = 0

        /** The stream's Screens, made on first use; after the stream ends, one that refuses watches and control. */
        fun screens(): Screens = lock.withLock {
            screens ?: host.screens(work, { requireNotNull(deviceId) { "This credential has no Device" } },
                { send(ServerEvent(ScreenOperations.ScreenFrame.name, ProtocolJson.encodeToJsonElement(ScreenFrame.serializer(), it))) },
                { send(ServerEvent(ScreenOperations.ScreenStatus.name, ProtocolJson.encodeToJsonElement(ScreenStreamStatus.serializer(), it))) }, !ended)
                .also { if (!ended) screens = it }
        }

        /** Marks the stream ended and hands back its live call and Screens to close. */
        fun end(): Pair<LiveCallSession?, Screens?> = lock.withLock { ended = true; liveCall to screens }

        /** Makes [call] the stream's live call; false once the stream has ended. */
        fun attachCall(call: LiveCallSession, sessionId: SessionId): Boolean = lock.withLock {
            if (ended || !work.isActive || !host.auth.valid(instance.credential.value)) return@withLock false
            voiceSessionId = sessionId
            liveCall = call
            true
        }

        /**
         * Counts a screen acknowledgement, and a refused one, against the WebSocket's per-minute budgets; false, and the stream
         * starts over, when one is spent.
         */
        fun countAck(refusedAck: Boolean): Boolean {
            val over = lock.withLock {
                val at = now()
                if (at - window >= 60_000) { window = at; acks = 0; refused = 0 }
                if (refusedAck) ++refused > security.messagesPerMinute else ++acks > security.screenAcksPerMinute
            }
            if (over) channel.close(IllegalStateException("Too many screen acknowledgements"))
            return !over
        }

        /** False, and the stream starts over, when it can't take [event]. */
        fun send(event: ServerEvent): Boolean = channel.trySend(event).isSuccess.also { sent ->
            if (!sent) channel.close(IllegalStateException("The event stream fell behind"))
        }
    }

    fun caller(credential: Credential, capabilities: Set<Capability>, stream: String? = null): Caller =
        GatewayCaller(credential, capabilities, host.auth.deviceOf(credential.value).takeUnless { Capability.Link in capabilities }, stream?.let { Instance(credential, it) })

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
        val stale = lock.withLock { instances.keys.filter { host.granted(it.credential) == null } }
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
        lock.withLock { streams.values.toList() }.filter {
            val granted = host.granted(it.instance.credential).orEmpty()
            name in it.names && if (managementOnly) it.management && Capability.Management in granted else Capability.Device in granted
        }.forEach { it.send(event) }
    }

    /**
     * The outbox of the stream [stream]: listens from now on, so a stream that opened it misses nothing after its opening. Its end
     * ends the stream's Session subscriptions and fails its pending Device calls.
     */
    fun events(names: Set<String>, management: Boolean, credential: Credential, stream: String): Flow<ServerEvent> {
        val instance = Instance(credential, stream)
        val listener = Listener(instance, names, management, Channel(eventBuffer))
        lock.withLock { streams[instance] = listener }
        return listener.channel.consumeAsFlow().onCompletion {
            withContext(NonCancellable) {
                lock.withLock { if (streams[instance] === listener) streams.remove(instance) }
                val (call, screens) = listener.end()
                listener.work.cancel()
                host.unsubscribe(listener)
                failCalls(instance)
                call?.close()
                screens?.let { listener.deviceId?.let { device -> it.close(device) } }
            }
        }
    }

    /**
     * Runs [block] after every other ordered operation of [key]'s Device (or credential) that arrived first, so ordered operations
     * (Live voice start, peer, pause, resume, end, and the rest the route table marks) never interleave for one Device.
     */
    suspend fun <T> ordered(key: String, block: suspend () -> T): T = lock.withLock { ordering.getOrPut(key) { Mutex() } }.withLock { block() }

    /**
     * Runs the voice request [request] of the stream [stream] so [cancelVoice] can stop it; `conflict` when one with that id is
     * running, and a cancelled request answers `conflict` too. Without a stream or request id it just runs.
     */
    suspend fun voiceRequest(credential: Credential, stream: String?, request: String?, block: suspend () -> Outcome<JsonElement>): Outcome<JsonElement> {
        val listener = stream?.let { lock.withLock { streams[Instance(credential, it)] } }
        if (listener == null || request == null) return block()
        val job = lock.withLock {
            if (request in listener.cancelledVoice) return Outcome.Failed(VoiceCancelled)
            if (request in listener.voiceRequests) null
            else listener.work.async(start = CoroutineStart.LAZY) { block() }.also { listener.voiceRequests[request] = it }
        } ?: return Outcome.Failed(VoiceError.RequestActive.toWireError())
        return try {
            job.start()
            job.await()
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) { job.cancel(); throw e }
            Outcome.Failed(VoiceCancelled)
        } finally {
            lock.withLock { if (listener.voiceRequests[request] === job) listener.voiceRequests.remove(request) }
        }
    }

    /**
     * Runs the screen acknowledgement [block] of the stream [stream] within the WebSocket's budgets: acknowledgements a minute, and
     * refused ones against its invalid-message budget. Spending either ends the stream, as it ends a WebSocket connection.
     */
    suspend fun screenAck(credential: Credential, stream: String?, block: suspend () -> Outcome<JsonElement>): Outcome<JsonElement> {
        val listener = stream?.let { lock.withLock { streams[Instance(credential, it)] } } ?: return block()
        if (!listener.countAck(refusedAck = false)) return Outcome.Failed(OverBudget)
        val outcome = block()
        if (outcome is Outcome.Failed && !listener.countAck(refusedAck = true)) return Outcome.Failed(OverBudget)
        return outcome
    }

    /** Cancels [request] and remembers the stream's last 256 cancellations, including requests that haven't arrived yet. */
    suspend fun cancelVoice(credential: Credential, stream: String?, request: String) {
        val listener = stream?.let { lock.withLock { streams[Instance(credential, it)] } } ?: return
        lock.withLock {
            listener.cancelledVoice.remove(request)
            listener.cancelledVoice.add(request)
            if (listener.cancelledVoice.size > 256) listener.cancelledVoice.remove(listener.cancelledVoice.first())
            listener.voiceRequests[request]?.also { it.cancel() }
        }?.join()
    }

    /** Tells the live calls on [sessionId] about [text]. */
    suspend fun notifyVoice(sessionId: SessionId, text: String) =
        lock.withLock { streams.values.filter { it.voiceSessionId == sessionId }.mapNotNull { it.liveCall } }.forEach { it.notify(text) }

    /** Answers a pending Device call: it must come from the stream it was sent on, name its generation and arrive before its deadline. */
    fun answer(call: String, answer: DeviceCallAnswer, credential: Credential, stream: String?): Outcome<Unit> {
        val waiting = lock.withLock { pending[call] } ?: return Outcome.Failed(WireError(WireErrorCode.NotFound, "No pending Device call $call"))
        if (stream == null || waiting.instance != Instance(credential, stream))
            return Outcome.Failed(WireError(WireErrorCode.Forbidden, "Answer a Device call from the stream it was sent on"))
        if (answer.generation != waiting.generation || !lock.withLock { current(waiting.deviceId, waiting.instance, waiting.generation) })
            return Outcome.Failed(WireError(WireErrorCode.Conflict, "The call belongs to another election"))
        if (now() > waiting.deadline) return Outcome.Failed(WireError(WireErrorCode.Conflict, "The call is past its deadline"))
        if (!waiting.answer.complete(answer)) return Outcome.Failed(WireError(WireErrorCode.Conflict, "The call was already answered"))
        return Outcome.Ok(Unit)
    }

    /** The pending Device call ids, for tests. */
    fun pendingCalls(): Set<String> = lock.withLock { pending.keys.toSet() }

    /** The stream Device [deviceId] elected, for tests. */
    fun electedStream(deviceId: String): String? = lock.withLock { elected[deviceId]?.instance?.stream }

    /** Whether [instance] is attached and holds Device [deviceId]'s election at [generation]; call under [lock]. */
    private fun current(deviceId: String, instance: Instance, generation: Long) = elected[deviceId] == Elected(instance, generation) && instance in instances

    /** Sends [operation] to [instance] and waits for its answer; fails when the stream ends, the deadline passes or the Device fails it. */
    private suspend fun <P, R> call(instance: Instance, deviceId: String, generation: Long, operation: DeviceCall<P, R, *>, params: P): R {
        val id = ids()
        val waiting = Pending(instance, deviceId, generation, now() + callTimeout.inWholeMilliseconds, CompletableDeferred())
        // A receiver captured before a detach or re-election finds its election gone here, and nothing is sent.
        val listener = lock.withLock { streams[instance]?.takeIf { current(deviceId, instance, generation) }?.also { pending[id] = waiting } } ?: error("Device disconnected")
        try {
            val call = RuntimeDeviceCall(id, operation.name, generation, waiting.deadline, ProtocolJson.encodeToJsonElement(operation.params, params))
            check(listener.send(ServerEvent(StreamEvents.DeviceCall, ProtocolJson.encodeToJsonElement(RuntimeDeviceCall.serializer(), call)))) { "Device disconnected" }
            val answer = withTimeoutOrNull(callTimeout) { waiting.answer.await() } ?: error("The Device didn't answer in time")
            answer.error?.let { error(it.message) }
            return ProtocolJson.decodeFromJsonElement(operation.reply, answer.result ?: JsonNull)
        } finally {
            lock.withLock { pending.remove(id) }
        }
    }

    private fun failCalls(instance: Instance) = lock.withLock {
        pending.values.filter { it.instance == instance }.forEach { it.answer.completeExceptionally(IllegalStateException("Device disconnected")) }
    }

    /** Makes [instance] its Device's receiving stream for [tools], at a new generation; the stream it replaces stops receiving. */
    private suspend fun elect(instance: Instance, holder: Presence, deviceId: String, tools: Set<DeviceToolKind>) = change {
        val (generation, previous) = lock.withLock {
            val generation = ++generations
            // Calls of every earlier election, this stream's own included, fail with it, so none can still be answered.
            pending.values.filter { it.deviceId == deviceId }.forEach { it.answer.completeExceptionally(IllegalStateException("The Device elected another stream")) }
            generation to elected.put(deviceId, Elected(instance, generation))?.instance
        }
        if (previous != null && previous != instance) connected(previous)?.let(::unelect)
        holder.election?.let { host.disconnectDevice(it.deviceId, it.read, it.act) }
        val election = Election(deviceId, generation, tools, { call(instance, deviceId, generation, DeviceOperations.Read, it) }, { call(instance, deviceId, generation, ComputerOperations.Act, it) })
        holder.election = election
        if (connected(instance) === holder) register(election, holder) else unelect(holder)
        false
    }

    private fun register(election: Election, holder: Presence) =
        host.connectDevice(election.deviceId, election.tools, holder.watching, election.read, election.act)

    private fun unelect(holder: Presence) {
        val election = holder.election ?: return
        holder.election = null
        val instance = lock.withLock { elected.entries.firstOrNull { it.key == election.deviceId && instances[it.value.instance] === holder }?.also { elected.remove(it.key) }?.value?.instance }
        host.disconnectDevice(election.deviceId, election.read, election.act)
        instance?.let(::failCalls)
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
            current.election?.let { if (elected[it.deviceId]?.instance == instance) elected.remove(it.deviceId) }
            host.surfaces.disconnect(current)
            current
        }
        if (holder.election != null) {
            host.disconnectDevice(holder.election!!.deviceId, holder.election!!.read, holder.election!!.act)
            holder.election = null
            failCalls(instance)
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
        override val linked = Capability.Link in capabilities
        override val browser = credential.mode == CredentialMode.Cookie
        private val listener get() = instance?.let { lock.withLock { streams[it] } }
        override val subscriber: SessionLog.Subscriber get() = listener ?: SessionLog.Subscriber { false }
        override val subscribes get() = listener != null
        override val screens: Screens get() = listener?.screens() ?: host.screens(scope, ::requireDevice, {}, {}, watchable = false)
        override val surfaceCatalogs: List<UiCatalog> get() = connected(instance)?.let(host.surfaces::forRun).orEmpty()
        override fun <T> offer(type: Event<T>, payload: T) =
            listener?.send(ServerEvent(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload))) ?: false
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
                if (connected(instance) === holder) {
                    host.setViewing(holder, viewing.takeIf { holder.watching })
                    if (holder.watching != was) holder.election?.let { register(it, holder) }
                }
                (holder.watching != was).also { if (it) host.capabilitiesChanged() }
            }
        }

        override suspend fun setDeviceTools(tools: Set<DeviceToolKind>) {
            host.auth.setTools(token, tools)
            val holder = connected(instance)
            if (holder != null && deviceId != null) elect(instance!!, holder, deviceId, tools)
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
            if (browser) raise(DeviceError.BrowserCredentials)
            val replacement = host.auth.rotate(token)
            deviceId?.let(host::disconnect)
            return replacement
        }

        /** Tells the stream the subscription ended, so its last frame leaves the replay buffer. */
        override fun unwatchScreen(id: String) {
            listener?.send(ServerEvent(ScreenOperations.ScreenStatus.name, ProtocolJson.encodeToJsonElement(ScreenStreamStatus.serializer(), ScreenStreamStatus(id, ScreenStatus.Unavailable, "Screen unwatched"))))
        }
        context(_: Raise<VoiceError>)
        override suspend fun startLiveCall(params: LiveCallParams): LiveCallAnswer {
            val listener = listener ?: raise(VoiceError.Invalid(NotConnected))
            if (listener.liveCall?.active == true) raise(VoiceError.CallActive)
            val emit = { update: LiveCallUpdate -> listener.send(ServerEvent(VoiceOperations.CallUpdate.name, ProtocolJson.encodeToJsonElement(LiveCallUpdate.serializer(), update))) }
            // Started in the stream's scope, so ending the stream stops a startup still running, and the call never outlives it.
            val starting = listener.work.async { either { host.startLiveCall(params, listener.work, emit) { listener.attachCall(it, params.sessionId) } } }
            val started = try {
                starting.await()
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) { starting.cancel(); throw e }
                raise(VoiceError.CallFailed(StreamEnded))
            }
            return started.getOrElse { raise(it) }
        }
        private fun call(callId: String) = listener?.liveCall?.takeIf { it.id == callId }
        override suspend fun liveCallPeer(params: LivePeerParams) { call(params.callId)?.peer(params.state) }
        override suspend fun pauseLiveCall(callId: String) { call(callId)?.pause() }
        override suspend fun resumeLiveCall(callId: String) { call(callId)?.resume() }
        override suspend fun endLiveCall(callId: String) { call(callId)?.end() }
        context(_: Raise<ExecutionError>)
        override suspend fun remoteExecution(call: RemoteExecutionCall): RemoteExecutionResult = host.remoteExecution(token, call)
    }
}

private val VoiceCancelled = WireError(WireErrorCode.Conflict, "The voice request was cancelled")
private val OverBudget = WireError(WireErrorCode.Unavailable, "Too many screen acknowledgements; the event stream closed")
internal const val StreamEnded = "The event stream ended"
private val NotConnected = "Send this with the ${StreamEvents.StreamHeader} header of a connected event stream"
