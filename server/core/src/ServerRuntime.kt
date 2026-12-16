package kinuvo.server

import kinuvo.protocol.provider.ProviderOperations
import kinuvo.protocol.operation.Event
import kinuvo.protocol.knowledge.KnowledgeOperations
import kinuvo.protocol.board.TaskOperations
import kinuvo.protocol.artifact.ArtifactOperations
import arrow.core.raise.Raise
import kinuvo.server.devices.*
import kinuvo.server.reflection.*
import kinuvo.server.screens.*
import co.touchlab.stately.concurrency.withLock
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.server.execution.*
import kinuvo.harness.*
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
import kinuvo.protocol.screen.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.usage.*
import kinuvo.protocol.voice.*
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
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
    val remoteLinks: RemoteLinks = RemoteLinks({ harness.sources.clock.now().toEpochMilliseconds() }),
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
            gateway.notifyVoice(sessionId, text)
        }
    }
    private val assembly = ServerAssembly(harness, auth, name, scope, hub, executionRegistry, executionFactory, nativeFactory, executionStorage, inboxJournal, remoteLinks, remoteHarness, prepareAttachment)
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

    private fun unwatched(): Boolean = !gateway.watching

    private fun connectedDevices(): Set<String> = gateway.connectedDevices()

    suspend fun start(schedule: Boolean = false) = lifecycle.withLock {
        check(!closed) { "Server is closed" }
        check(!started) { "Server already started" }
        started = true
        try {
            harness.database?.let { auth.load(it); remoteLinks.load(it) }
            assembly.workflows.recover()
            external.reload()
            external.recover()
            harness.log.recoverOrphanedToolCalls(external::pendingRemoteRuns, external::owns)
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
        } finally {
            try { scope.coroutineContext[Job]?.cancelAndJoin() } finally { try { assembly.devicePush?.close() } finally { harness.close() } }
        }
    }

    suspend fun rotateBrowserToken(token: String): String = auth.rotate(token)

    private fun <T> broadcast(type: Event<T>, payload: T) {
        seq.incrementAndFetch()
        gateway.publish(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload), Capability.Management in type.capabilities)
    }

    companion object {
        val handledMethods = setOf(VoiceOperations.Cancel.name)
    }
}
