package kinuvo.server

import kinuvo.protocol.provider.ProviderOperations
import kinuvo.protocol.operation.Event
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.board.TaskOperations
import kinuvo.protocol.artifact.ArtifactOperations
import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import kinuvo.server.devices.*
import kinuvo.server.tools.AgentManagement
import kinuvo.server.reflection.*
import kinuvo.server.screens.*
import co.touchlab.stately.collections.ConcurrentMutableMap
import co.touchlab.stately.collections.ConcurrentMutableSet
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.harness.ToolReports
import kinuvo.harness.Agent
import kinuvo.server.execution.*
import kinuvo.harness.*
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.serializer
import kotlinx.serialization.json.JsonObject
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.browser.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.computer.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.push.PushSubscription
import kinuvo.protocol.screen.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.usage.*
import kinuvo.protocol.voice.*
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.Interrupt
import kinuvo.protocol.agui.RunOutcome
import kotlin.concurrent.Volatile
import kotlin.uuid.Uuid
import kotlin.time.Duration.Companion.milliseconds
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.CredentialMode
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.operation.Catalog
import kinuvo.protocol.runtime.OperationRuntime

private val log = KotlinLogging.logger("kinuvo.server")

/** Builds the harness for linked Servers; [readiness] reports each connection going online or offline. */
typealias RemoteHarnessFactory = (readiness: suspend (connectionId: String, online: Boolean, code: String) -> Unit) -> RemoteHarness

@OptIn(ExperimentalAtomicApi::class)
class ServerRuntime(
    val harness: AgentRuntime,
    val auth: PeerRegistry,
    private val routes: Routes,
    private val name: String = "kinuvo",
    private val foregroundOnly: Boolean = false,
    private val security: ConnectionSecurity = ConnectionSecurity(),
    executionRegistry: ExecutionRegistry = ExecutionRegistry(),
    private val executionFactory: ExecutionFactory? = null,
    nativeFactory: ExecutionFactory = harness.native,
    private val executionStorage: ExecutionRecoveryStore,
    /** Where each Session's queued messages and pending wakes are journalled, to survive a restart. */
    inboxJournal: InboxJournal,
    val remoteLinks: RemoteLinks = RemoteLinks(),
    remoteHarness: RemoteHarnessFactory? = null,
    private val prepareAttachment: (UploadAttachmentParams) -> UploadAttachmentParams = { it },
    /** Held while a live voice call runs, so the host keeps serving it in real time. */
    private val keepAwake: () -> AutoCloseable = { AutoCloseable {} },
) {
    private val scope = CoroutineScope(SupervisorJob() + harness.sources.dispatchers.default).also { harness.interactions.scope = it }
    val executions = executionRegistry
    private val hub = object : ServerHub {
        override val capabilities: ServerCapabilities get() = this@ServerRuntime.capabilities
        override val scheduling: Boolean get() = this@ServerRuntime.scheduling
        override val sequence: Long get() = seq.load()
        override fun <T> broadcast(type: Event<T>, payload: T) = this@ServerRuntime.broadcast(type, payload)
        override fun changedCapabilities() = this@ServerRuntime.changedCapabilities()
        override suspend fun notifyVoice(sessionId: SessionId, text: String) {
            clients.block { it.toList() }.filter { it.voiceSessionId == sessionId }.forEach { it.liveCall?.notify(text) }
            gateway.notifyVoice(sessionId, text)
        }
    }
    private val assembly = ServerAssembly(harness, auth, name, scope, hub, executionRegistry, executionFactory, nativeFactory, executionStorage, inboxJournal, remoteLinks, remoteHarness, prepareAttachment)
    private val clients = ConcurrentMutableSet<Client>()
    private val seq = AtomicLong(0)
    private val runs = assembly.runs
    private val external = assembly.external
    private val services = assembly.services
    suspend fun persistExecutionAttachment(state: ExecutionState, data: AttachmentData): Attachment = assembly.persistExecutionAttachment(state, data)
    private val credentials = GatewayCredentials(auth, remoteLinks)
    private val gateway: GatewayClients = GatewayClients(object : GatewayHost {
        override val auth get() = this@ServerRuntime.auth
        override fun granted(credential: Credential) = credentials.capabilities(credential)
        context(_: Raise<ExecutionError>)
        override suspend fun remoteExecution(token: String, call: RemoteExecutionCall) = assembly.execution.remoteExecution(token, call)
        override suspend fun setViewing(holder: SessionLog.Subscriber, sessionId: SessionId?) = harness.log.setViewing(holder, sessionId)
        override val surfaces get() = harness.uiCatalogs
        override fun connectedDevices() = this@ServerRuntime.connectedDevices()
        override fun disconnect(id: String) = clients.block { it.filter { c -> c.deviceId == id } }.forEach { it.disconnect() }
        override fun devicesChanged() = broadcast(DeviceOperations.DevicesChanged, Unit)
        override fun capabilitiesChanged() = changedCapabilities()
        override suspend fun watchingChanged() { if (foregroundOnly && unwatched()) stopWaiting() }
        override suspend fun unsubscribe(subscriber: SessionLog.Subscriber) {
            harness.log.unsubscribeAll(subscriber)
            harness.artifacts.states.disconnect(subscriber)
        }
        override fun connectDevice(id: String, tools: Set<DeviceToolKind>, active: Boolean, read: DeviceRead, act: ComputerAct) = harness.devices.lock.withLock {
            harness.devices.connect(id, tools, active, read)
            if (DeviceToolKind.Computer in tools) harness.computers.connect(id, act) else harness.computers.disconnect(id, act)
        }
        override fun disconnectDevice(id: String, read: DeviceRead, act: ComputerAct) = harness.devices.lock.withLock {
            harness.devices.disconnect(id, read)
            harness.computers.disconnect(id, act)
        }
        context(_: Raise<VoiceError>)
        override suspend fun startLiveCall(params: LiveCallParams, scope: CoroutineScope, emit: (LiveCallUpdate) -> Boolean, attach: (LiveCallSession) -> Boolean) =
            voiceCalls.start(params, scope, emit, attach)
        override fun screens(scope: CoroutineScope, device: () -> String, emit: (ScreenFrame) -> Unit, status: (ScreenStreamStatus) -> Unit, watchable: Boolean) =
            Screens(harness.computers, { harness.browser }, { owner -> assembly.browserAccess.validateScreen(owner) }, scope, device, assembly.screenBudget, emit, status, watchable)
    }, scope, { harness.sources.clock.now().toEpochMilliseconds() }, { harness.sources.ids.next() }, security = security)
    /** This Server through the gateway contract of `protocol/runtime`; its epoch changes with every runtime. */
    val operations: OperationRuntime = KernelRuntime(routes, { services }, gateway, Uuid.random().toString(), security.validationIntervalMillis.milliseconds, security.gateway, credentials, ::bootstrap, ::description) { Uuid.random().toString() }
    private fun description(credential: Credential, granted: Set<Capability>) = ConnectionDescription(
        operations = operations.catalog, events = Catalog.events.map { it.descriptor }, granted = granted,
        serverName = name, capabilities = capabilities, deviceId = auth.deviceOf(credential.value).takeUnless { Capability.Link in granted }, usage = harness.usage.value)

    private suspend fun bootstrap(params: BootstrapParams, credential: Credential?, peer: String?): Outcome<BootstrapResult> {
        if (params.device.isBlank() || (credential == null) == (params.pairingCode == null))
            return Outcome.Failed(WireError(WireErrorCode.InvalidParams, "Supply a Device name and exactly one credential or pairing code"))
        val linked = credential?.let { credentials.capabilities(it)?.contains(Capability.Link) } == true
        val token = if (linked) requireNotNull(credential).value else auth.authenticate(params.device, credential?.value, params.pairingCode, peer)
        if (token == null) return Outcome.Failed(WireError(WireErrorCode.Unauthenticated,
            if (credential == null) "Invalid or expired pairing code" else "Invalid or expired credential"))
        val resolved = Credential(token, credential?.mode ?: CredentialMode.Bearer)
        val granted = credentials.capabilities(resolved) ?: return Outcome.Failed(WireError(WireErrorCode.Unauthenticated, "Invalid or expired credential"))
        if (linked) assembly.execution.linkedConnected(token, peer)
        if (Capability.Management in granted) params.timeZone?.let { zone -> runCatching { harness.timeZone = TimeZone.of(zone) } }
        return Outcome.Ok(BootstrapResult(token, description(resolved, granted)))
    }

    private val voiceCalls = LiveCallBridge(harness, assembly.voice, executions, assembly.execution, assembly.admin, assembly.dispatch, runs, keepAwake)
    private var scheduling = false
    private var started = false
    private var closed = false
    private val lifecycle = Mutex()

    val capabilities: ServerCapabilities get() = ServerCapabilities(harness.serverId, harness.features + setOf(ServerFeature.Screens, ServerFeature.SessionInbox) + (if (auth.pairable) setOf(ServerFeature.Pairing) else emptySet()) + (if (assembly.execution.tunnelInvites) setOf(ServerFeature.LinkInvite) else emptySet()) + (if (assembly.execution.tunnelJoin) setOf(ServerFeature.LinkJoin) else emptySet()) + (if (assembly.devicePush != null) setOf(ServerFeature.Push) else emptySet()),
        if (foregroundOnly) ExecutionLifetime.Foreground else ExecutionLifetime.Continuous,
        if (scheduling) WakeSupport.Scheduled else WakeSupport.None, integrations = (harness.integrations + (if (executionFactory != null) mapOf(Integration.Harness to setOf("acp", "remote")) else mapOf(Integration.Harness to setOf("remote")))).mapKeys { it.key.name }, platform = harness.platform, voice = assembly.voice.providers.setup)
    /** Runs going and the events they've produced; a foreground-only host keeps them alive while it can. */
    val runActivity get() = runs.activity

    /**
     * With nobody watching, runs paused on an Approval or a question can't go on, so they stop, now or once they pause;
     * the rest keep going. A Connect waits on the user signing in elsewhere, which needs leaving the app, so it's exempt.
     */
    private suspend fun stopWaiting() {
        val waiting = runs.sessions().filter { harness.log.status(it) == SessionStatus.Waiting && !connecting(it) }
        waiting.forEach(runs::stop)
        executions.catalog().agents.flatMap { harness.store.sessions(it.id) }.filter { harness.log.status(it.id) == SessionStatus.Waiting && !connecting(it.id) }.forEach { external.stop(it.id) }
        waiting.forEach { runs.join(it) }
    }

    private suspend fun connecting(sessionId: SessionId) = harness.log.pending(sessionId).any { it is PendingInteraction.Connect }

    private fun changedCapabilities() {
        broadcast(SessionOperations.CapabilitiesChanged, Unit)
        if (started) scope.launch { assembly.dispatch.retry() }
    }
    init {
        auth.onTailcatChanged(::changedCapabilities)
        scope.launch { credentials.changes.collect { gateway.invalidate() } }
        if (foregroundOnly) harness.log.onChange { info ->
            if (info.status == SessionStatus.Waiting && unwatched()) scope.launch { if (!connecting(info.id)) assembly.dispatch.stop(info.id) }
        }
    }

    private val toolRegistration = Mutex()

    private fun unwatched(): Boolean = clients.block { it.none { c -> c.watching } } && !gateway.watching

    private fun connectedDevices(): Set<String> = clients.block { c -> c.mapNotNull { it.deviceId }.toSet() } + gateway.connectedDevices()

    suspend fun start(schedule: Boolean = false) = lifecycle.withLock {
        check(!closed) { "Server is closed" }
        check(!started) { "Server already started" }
        started = true
        try {
            harness.database?.let { auth.load(it) }
            assembly.workflows.recover()
            external.reload()
            external.recover()
            harness.log.recoverOrphanedToolCalls(external::owns)
            assembly.dispatch.recoverInbox()
            scope.launch { harness.usage.filterNotNull().collect { broadcast(ProviderOperations.Usage, it) } }
            harness.log.onChange { if (!it.hidden) broadcast(SessionOperations.SessionChanged, it) }
            harness.log.onEvent(assembly.notifications::on)
            harness.mcp.onSignInNeeded(assembly.notifications::mcpSignInNeeded)
            harness.routines.onChange { agent, routines -> broadcast(RoutineOperations.RoutinesChanged, RoutinesChanged(agent.id, routines)) }
            harness.knowledge.onChange { broadcast(KnowledgeOperations.KnowledgeChanged, it) }
            harness.tasks.onChange { broadcast(TaskOperations.TaskChanged, it) }
            harness.artifacts.onChange { broadcast(ArtifactOperations.ArtifactChanged, it) }
            harness.browser?.onChange { broadcast(BrowserOperations.BrowserChanged, it); broadcast(ScreenOperations.ScreensChanged, it) }
            harness.computers.onChange = { broadcast(ComputerOperations.ComputersChanged, it); broadcast(ScreenOperations.ScreensChanged, null) }
            harness.modelProviders.mapNotNull { it.downloads }.forEach { downloads -> scope.launch {
                var installed: Set<String>? = null
                downloads.changes.collect { state ->
                    broadcast(ProviderOperations.ProvidersChanged, assembly.logins.list())
                    val now = state.models.filter { it.installed }.mapTo(mutableSetOf()) { it.id }
                    if (installed != null && now != installed) changedCapabilities()
                    installed = now
                }
            } }
            assembly.workflows.resume()
            if (schedule) { assembly.scheduler.start(); assembly.dispatcher.start() }
            scheduling = schedule
            for (connection in executions.catalog().connections) {
                executions.offline(connection.config.id, "Checking harness", "checking")
                scope.launch {
                    try { assembly.execution.checkHarness(connection.config) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { log.warn(e) { "Harness check failed: ${connection.config.name}" } }
                }
            }
        } catch (e: Throwable) {
            try { shutdown() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
            throw e
        }
    }

    /** Stops every run, except one only waiting on a Connect: that wait needs leaving the app, and costs nothing while it does. */
    suspend fun stopRuns() = runs.stopAll(except = runs.sessions().filter { connecting(it) }.toSet())
    suspend fun close() = withContext(NonCancellable) { lifecycle.withLock { shutdown() } }

    private suspend fun shutdown() = withContext(NonCancellable) {
        if (closed) return@withContext
        closed = true
        try {
            assembly.dispatch.close()
            external.close()
            runs.stopAll()
            clients.block { it.toList() }.forEach { it.disconnect() }
        } finally {
            try { scope.coroutineContext[Job]?.cancelAndJoin() } finally { try { assembly.devicePush?.close() } finally { harness.close() } }
        }
    }


    private inner class Client(private val connection: FrameConnection) : SessionLog.Subscriber, Caller {
        override val subscriber: SessionLog.Subscriber get() = this
        @Volatile override var capabilities: Set<Capability> = emptySet()
        override val surfaceCatalogs get() = harness.uiCatalogs.forRun(this)
        var liveCall: LiveCallSession? = null
        var voiceSessionId: SessionId? = null
        var callScope: CoroutineScope = scope
        override val browser = connection.credential != null
        val outbox = Channel<Frame>(OUTBOX_SIZE)
        val screenFrames = ScreenFrameLane()
        override val screens = Screens(harness.computers, { harness.browser }, { owner -> assembly.browserAccess.validateScreen(owner) }, scope, { requireNotNull(deviceId) }, assembly.screenBudget,
            screenFrames::offer, { screenFrames.remove(it.subscription); offer(frame(ScreenOperations.ScreenStatus, it)) })
        @Volatile override var watching = true
        @Volatile override var tolerantEntries = false
        @Volatile var token: String? = null
        private val credentialLock = Lock()
        override var linked = false
        /** Held from before a rotation commits until the connection holds its replacement, so the credential never reads as revoked in between. */
        @Volatile private var rotating = false
        fun valid() = rotating || credentialLock.withLock { token?.let { if (linked) remoteLinks.exposure(it) != null else auth.valid(it) } != false }
        fun <T> authenticated(block: (String) -> T): T = credentialLock.withLock { block(requireNotNull(token)) }
        override var deviceId: String? = null
        var tools: Set<DeviceToolKind> = emptySet()
        @Volatile var closeAfterResponse: String? = null
        private val pending = ConcurrentMutableMap<String, CompletableDeferred<Frame.Response>>()
        val readDevice: suspend (DeviceToolRequest) -> DeviceToolResult = { p ->
            val id = Uuid.random().toString()
            val response = CompletableDeferred<Frame.Response>()
            pending[id] = response
            try {
                check(offer(Frame.Request(id, DeviceOperations.Read.name, ProtocolJson.encodeToJsonElement(DeviceOperations.Read.params, p)))) { "Device disconnected" }
                val result = response.await()
                check(result.ok) { "Device read failed" }
                ProtocolJson.decodeFromJsonElement(DeviceOperations.Read.reply, result.payload)
            } finally { pending.remove(id) }
        }

        val actComputer: suspend (ComputerRequest) -> ComputerResult = { p ->
            val id = Uuid.random().toString()
            val response = CompletableDeferred<Frame.Response>()
            pending[id] = response
            try {
                check(offer(Frame.Request(id, ComputerOperations.Act.name, ProtocolJson.encodeToJsonElement(ComputerOperations.Act.params, p)))) { "Device disconnected" }
                val result = response.await()
                check(result.ok) { result.error?.message ?: "The Device couldn't do that" }
                ProtocolJson.decodeFromJsonElement(ComputerOperations.Act.reply, result.payload)
            } finally { pending.remove(id) }
        }

        val watcher: (ComputerFrame) -> Unit = { offer(frame(ComputerOperations.ComputerFrameEvent, it)) }

        fun response(response: Frame.Response) { pending.remove(response.id)?.complete(response) }

        private var detached = false

        /** Records the Device's tools without offering them to runs; [registerTools] does that once the Connect answer is queued. */
        suspend fun recordTools(tools: Set<DeviceToolKind>) {
            this.tools = tools
            deviceId = auth.setTools(requireNotNull(token), tools)
        }

        /** Persists this connection's tools and makes it the Device's one connection; registrations are serialized, so a replaced connection can't take the Device back. */
        private suspend fun publishTools() {
            if (detached) return
            try { deviceId = auth.setTools(requireNotNull(token), tools) }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalStateException) { return }
            harness.devices.lock.withLock {
                if (detached) return@withLock
                val id = requireNotNull(deviceId)
                harness.devices.connect(id, tools, watching, readDevice)
                if (DeviceToolKind.Computer in tools) harness.computers.connect(id, actComputer) else harness.computers.disconnect(id, actComputer)
            }
        }

        suspend fun registerTools() = toolRegistration.withLock { publishTools() }

        suspend fun refreshTools(tools: Set<DeviceToolKind> = this.tools) = toolRegistration.withLock {
            if (deviceId?.let { harness.devices.owns(it, readDevice) } != true) return@withLock
            this.tools = tools
            publishTools()
        }

        fun detachTools() {
            harness.computers.unwatchAll(watcher)
            harness.devices.lock.withLock { detached = true; deviceId?.let { harness.devices.disconnect(it, readDevice); harness.computers.disconnect(it, actComputer) } }
            pending.block { map -> map.values.toList().also { map.clear() } }.forEach { it.completeExceptionally(IllegalStateException("Device disconnected")) }
        }

        override fun <T> offer(type: Event<T>, payload: T): Boolean = offer(frame(type, payload))

        override fun requireDevice() = requireNotNull(deviceId)

        context(_: Raise<SurfaceError>)
        override fun setSurfaceCatalogs(catalogs: List<UiCatalog>) = harness.uiCatalogs.connect(this, catalogs)

        context(_: Raise<DeviceError>)
        override suspend fun presence(active: Boolean, viewing: SessionId?) {
            if (linked) return
            harness.log.setViewing(this, viewing.takeIf { active })
            if (watching == active) return
            watching = active
            refreshTools()
            if (foregroundOnly && unwatched()) stopWaiting()
            changedCapabilities()
        }

        override suspend fun setDeviceTools(tools: Set<DeviceToolKind>) {
            refreshTools(tools)
            changedCapabilities()
            broadcast(DeviceOperations.DevicesChanged, Unit)
        }

        context(_: Raise<DeviceError>)
        override suspend fun setPush(subscription: PushSubscription?) {
            ensure(subscription == null || subscription.endpoint.startsWith("https://")) { DeviceError.Invalid("Push endpoints must use HTTPS") }
            auth.setPush(authenticated { it }, subscription)
            broadcast(DeviceOperations.DevicesChanged, Unit)
        }

        override fun pairedDevices(): List<PairedDeviceInfo> {
            val connected = connectedDevices()
            return authenticated(auth::paired).map { it.copy(connected = it.id in connected) }
        }

        context(_: Raise<DeviceError>)
        override suspend fun revokeDevice(id: String, requestId: String) {
            if (!management && deviceId != id) raise(DeviceError.ManagementRequired)
            if (deviceId == id) closeAfterResponse = requestId
            if (!auth.revoke(id)) raise(DeviceError.NotFound(id))
            clients.block { it.filter { c -> c.deviceId == id && c !== this } }.forEach { it.disconnect() }
            if (deviceId == id) closeAfterResponse = requestId
            broadcast(DeviceOperations.DevicesChanged, Unit)
        }

        context(_: Raise<DeviceError>)
        override suspend fun rotateToken(): String {
            if (browser) raise(DeviceError.BrowserCredentials)
            rotating = true
            val replacement = try {
                auth.rotate(authenticated { it }).also { replacement -> credentialLock.withLock { token = replacement } }
            } finally { rotating = false }
            clients.block { it.filter { c -> c.deviceId == deviceId && c !== this } }.forEach { it.disconnect() }
            return replacement
        }

        override fun unwatchScreen(id: String) = screenFrames.remove(id)

        context(_: Raise<VoiceError>)
        override suspend fun startLiveCall(params: LiveCallParams): LiveCallAnswer {
            if (liveCall?.active == true) raise(VoiceError.CallActive)
            return voiceCalls.start(params, callScope, { offer(frame(VoiceOperations.CallUpdate, it)) }) { voiceSessionId = params.sessionId; liveCall = it; true }
        }

        override suspend fun liveCallPeer(params: LivePeerParams) { call(params.callId)?.peer(params.state) }
        override suspend fun pauseLiveCall(callId: String) { call(callId)?.pause() }
        override suspend fun resumeLiveCall(callId: String) { call(callId)?.resume() }
        override suspend fun endLiveCall(callId: String) { call(callId)?.end() }
        private fun call(callId: String) = liveCall?.takeIf { it.id == callId }

        context(_: Raise<ExecutionError>)
        override suspend fun remoteExecution(call: RemoteExecutionCall) = assembly.execution.remoteExecution(requireNotNull(token), call)

        override fun offer(update: SessionUpdate): Boolean = offer(frame(SessionOperations.Updates, update.forCaller(management, tolerantEntries)))

        fun offer(text: Frame): Boolean {
            if (linked && text is Frame.Event) return true
            if (!valid()) { if (closeAfterResponse == null) disconnect(); return false }
            if (outbox.trySend(text).isSuccess) return true
            // The consumer (e.g. an embedded Server sharing the Device's own thread) didn't drain fast enough for
            // the outbox to take one more frame; this drops every live update until the Device reconnects.
            val kind = when (text) { is Frame.Request -> "request ${text.method}"; is Frame.Response -> "response"; is Frame.Event -> "event ${text.event}" }
            log.warn { "Outbox full for Device ${deviceId ?: "unknown"}: dropping the connection instead of $kind" }
            disconnect()
            return false
        }

        fun disconnect() {
            screenFrames.close()
            deviceId?.let { id -> scope.launch { screens.close(id) } }
            clients.remove(this)
            harness.uiCatalogs.disconnect(this)
            harness.artifacts.states.disconnect(this)
            detachTools()
            outbox.close()
            // Called while the log may hold its lock, so unsubscribing happens after.
            scope.launch {
                harness.log.unsubscribeAll(this@Client)
                connection.close()
            }
        }
    }

    suspend fun serve(connection: FrameConnection, tailcatPeer: String? = null) {
        val serving = scope.async(start = CoroutineStart.UNDISPATCHED) { serveConnection(connection, tailcatPeer) }
        try { serving.await() } finally { withContext(NonCancellable) { serving.cancelAndJoin() } }
    }

    suspend fun rotateBrowserToken(token: String): String {
        val replacement = auth.rotate(token)
        clients.block { it.filter { c -> !c.valid() } }.forEach { it.disconnect() }
        return replacement
    }

    @OptIn(ExperimentalSerializationApi::class)
    private suspend fun serveConnection(connection: FrameConnection, tailcatPeer: String?) {
        val client = Client(connection)
        val requests = CoroutineScope(currentCoroutineContext() + SupervisorJob(currentCoroutineContext()[Job]))
        client.callScope = requests
        val outstanding = Semaphore(security.concurrentRequests)
        val voiceRequests = ConcurrentMutableMap<String, Job>()
        val timeout = requests.launch { delay(security.authenticationTimeoutMillis); client.disconnect() }
        val validity = requests.launch {
            while (isActive) { delay(security.validationIntervalMillis); if (!client.valid() && client.closeAfterResponse == null) client.disconnect() }
        }
        var window = TimeSource.Monotonic.markNow()
        var messages = 0
        var screenAcks = 0
        val writer = requests.launch { try { while (isActive) {
            val next = client.outbox.tryReceive().getOrNull()?.let { false to it } ?: select<Pair<Boolean, Frame?>> {
                client.outbox.onReceiveCatching { it.isClosed to it.getOrNull() }
                client.screenFrames.ready.onReceiveCatching { signal ->
                    signal.isClosed to if (signal.isClosed) null else client.screenFrames.poll()?.let { frame(ScreenOperations.ScreenFrame, it) }
                }
            }
            val frame = next.second ?: if (next.first) break else continue
            if (!client.valid() && (frame !is Frame.Response || frame.id != client.closeAfterResponse)) {
                if (client.closeAfterResponse != null) { continue }
                client.disconnect(); break
            }
            withTimeout(15_000) { connection.send(frame) }
            if (frame is Frame.Response && frame.id == client.closeAfterResponse) client.disconnect()
        } } catch (e: CancellationException) { throw e }
        catch (e: Exception) { log.debug(e) { "Closing a connection: write failed" } }
        finally { client.disconnect() } }
        var authed = false
        try {
            connection.incoming.collect { decoded ->
                if (window.elapsedNow().inWholeMilliseconds >= 60_000) { window = TimeSource.Monotonic.markNow(); messages = 0; screenAcks = 0 }
                if (authed && client.valid() && client.closeAfterResponse == null && decoded is Frame.Request && decoded.method == ScreenOperations.Ack.name) {
                    if (++screenAcks > security.screenAcksPerMinute) { client.disconnect(); return@collect }
                    val response = handle(decoded, client)
                    if (!response.ok && ++messages > security.messagesPerMinute) { client.disconnect(); return@collect }
                    client.outbox.send(response)
                    return@collect
                }
                if (++messages > security.messagesPerMinute) { log.warn { "Closing a connection: over ${security.messagesPerMinute} messages a minute" }; client.disconnect(); return@collect }
                if (authed && !client.valid()) { if (client.closeAfterResponse == null) client.disconnect(); return@collect }
                if (client.closeAfterResponse != null) return@collect
                if (decoded is Frame.Response && authed) { client.response(decoded); return@collect }
                val request = decoded as? Frame.Request ?: return@collect
                if (!authed && request.method != ConnectionOperations.Connect.name) { connection.close(); return@collect }
                if (request.method == ConnectionOperations.Connect.name) {
                    val mismatch = try {
                        ProtocolJson.decodeFromJsonElement(ConnectionOperations.Connect.params, request.params); null
                    } catch (e: MissingFieldException) {
                        ConnectError.ProtocolMismatch.takeIf { "protocolVersion" in e.missingFields }
                    } catch (_: Exception) { null }
                    val response = mismatch?.let { request.failure(it) } ?: respond(request, ConnectionOperations.Connect) { p ->
                        if (authed) raise(ConnectError.AlreadyConnected)
                        val version = ProtocolVersion.negotiate(p.protocolVersion, p.minProtocolVersion ?: p.protocolVersion) ?: raise(ConnectError.ProtocolMismatch)
                        val supplied = connection.credential ?: p.token
                        client.linked = supplied?.let { remoteLinks.exposure(it) != null } == true
                        val token = (if (client.linked) supplied else auth.authenticate(p.device, supplied, if (connection.credential == null) p.pairingCode else null, tailcatPeer))
                            ?: raise(if (p.token != null) ConnectError.Unpaired else ConnectError.InvalidPairing)
                        client.token = token
                        client.capabilities = if (client.linked) setOf(Capability.Link) else auth.capabilities(token)
                        client.tolerantEntries = p.tolerantEntries
                        if (client.linked) assembly.execution.linkedConnected(token, tailcatPeer)
                        if (!client.linked && p.registerDeviceTools) client.recordTools(p.deviceTools)
                        if (!client.linked && auth.management(token)) p.timeZone?.let { zone -> runCatching { harness.timeZone = TimeZone.of(zone) } }
                        ConnectResult(token, name, harness.usage.value, capabilities, !client.linked && auth.management(token), version, client.deviceId)
                    }
                    if (!response.ok) client.closeAfterResponse = request.id
                    client.outbox.send(response)
                    if (response.ok && !authed) {
                        authed = true
                        timeout.cancel()
                        if (client.deviceId != null) client.registerTools()
                        clients.add(client)
                        broadcast(DeviceOperations.DevicesChanged, Unit)
                    }
                    return@collect
                }
                if (request.method == VoiceOperations.Cancel.name) {
                    client.outbox.send(respond(request, VoiceOperations.Cancel) { voiceRequests[it.requestId]?.cancelAndJoin() })
                    return@collect
                }
                val voice = request.method == VoiceOperations.Transcribe.name || request.method == VoiceOperations.Synthesize.name
                if (voice && request.id in voiceRequests) {
                    client.outbox.send(request.failure(VoiceError.RequestActive))
                    return@collect
                }
                val stateful = routes.ordered(request.method)
                if (!outstanding.tryAcquire()) { log.warn { "Closing a connection: over ${security.concurrentRequests} requests at once (${request.method})" }; client.disconnect(); return@collect }
                if (stateful) {
                    try { client.outbox.send(handle(request, client)) } finally { outstanding.release() }
                } else {
                    val job = requests.launch(start = CoroutineStart.LAZY) {
                        // A reply for a connection that closed meanwhile has nowhere to go.
                        try { client.outbox.send(handle(request, client)) } catch (_: ClosedSendChannelException) {}
                    }
                    if (voice) voiceRequests[request.id] = job
                    job.invokeOnCompletion { if (voice) voiceRequests.remove(request.id); outstanding.release() }
                    job.start()
                }
            }
        } finally {
            client.liveCall?.close()
            clients.remove(client)
            client.detachTools()
            if (authed) broadcast(DeviceOperations.DevicesChanged, Unit)
            client.outbox.close()
            requests.cancel()
            withContext(NonCancellable) { harness.log.unsubscribeAll(client); connection.close() }
        }
    }

    private suspend fun handle(r: Frame.Request, client: Client) = routes.dispatch(Call(services, client, r.id), r)

    private fun <T> broadcast(type: Event<T>, payload: T) {
        val text = frame(type, payload)
        val managementOnly = Capability.Management in type.capabilities
        clients.block { it.toList() }.filter { !managementOnly || it.management }.forEach { it.offer(text) }
        gateway.publish(text.event, text.payload, managementOnly)
    }

    private fun <T> frame(type: Event<T>, payload: T): Frame.Event = Frame.Event(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload), seq.incrementAndFetch())

    companion object {
        /** Methods the runtime answers itself, before any route: the handshake and cancelling a voice request on this connection. */
        val handledMethods = setOf(ConnectionOperations.Connect.name, VoiceOperations.Cancel.name)

        private const val OUTBOX_SIZE = 1024
        // Five seconds of 40 ms packets, leaving most of the outbox to other events.
    }
}
