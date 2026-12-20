package kinuvo.server

import arrow.core.raise.context.raise
import kinuvo.server.devices.*
import kinuvo.server.tools.ToolScope
import kinuvo.server.tools.AgentManagement
import kinuvo.server.reflection.*
import kinuvo.server.screens.*
import kinuvo.server.execution.*
import kinuvo.harness.*
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.browser.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.protocol.routine.RoutineOperations
import kinuvo.protocol.session.*
import kinuvo.protocol.team.TeamOperations
import kinuvo.protocol.workflow.WorkflowOperations
import kinuvo.protocol.operation.Event
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What the services need from the [ServerRuntime] they were built for: its connections and what it is doing. */
internal interface ServerHub {
    val capabilities: ServerCapabilities
    val scheduling: Boolean
    val sequence: Long
    fun <T> broadcast(type: Event<T>, payload: T)
    fun changedCapabilities()
    suspend fun notifyVoice(sessionId: SessionId, text: String)
}

/**
 * Builds the services of one Server and wires them to each other and to [harness]. The wiring has cycles (the services
 * need the harness, and the harness's tools need the services), so [harness]'s Agent management, Sub-agents and Teams are bound here, once.
 */
internal class ServerAssembly(
    val harness: AgentRuntime,
    auth: PeerRegistry,
    name: String,
    scope: CoroutineScope,
    private val hub: ServerHub,
    val executions: ExecutionRegistry,
    private val executionFactory: ExecutionFactory?,
    nativeFactory: ExecutionFactory,
    executionStorage: ExecutionRecoveryStore,
    private val inboxJournal: InboxJournal,
    val remoteLinks: RemoteLinks,
    remoteHarness: RemoteHarnessFactory?,
    prepareAttachment: (UploadAttachmentParams) -> UploadAttachmentParams,
) {
    private val remoteFactory = remoteHarness?.invoke { id, online, code ->
        val before = executions.catalog().connections.firstOrNull { it.config.id == id }
        if (before != null) {
            if (online) executions.negotiated(id, ExecutionCapabilities(cancel = true, questions = true, approvals = true))
            else executions.offline(id, if (code == "access_revoked") "Remote access revoked" else "Remote Server offline", code)
            if (before != executions.catalog().connections.firstOrNull { it.config.id == id }) catalogChanged()
        }
    }
    private val installedFactory = object : ExecutionFactory {
        override fun gates(config: HarnessConnection, mode: String?) =
            (if (config.connection is ExecutionConnection.Remote) remoteFactory else executionFactory)?.gates(config, mode) ?: HarnessGates.Unproven
        override suspend fun probe(config: HarnessConnection) = if (config.connection is ExecutionConnection.Remote) remoteFactory?.probe(config) ?: ExecutionProbe(ExecutionReadiness(true, false, "Remote Servers unavailable", "unsupported")) else executionFactory?.probe(config) ?: ExecutionProbe(ExecutionReadiness(true, false, "ACP unavailable", "unsupported"))
        override fun locate(binary: String) = executionFactory?.locate(binary)
        override suspend fun install(argv: List<String>, timeoutMillis: Long) = executionFactory?.install(argv, timeoutMillis) ?: HarnessInstallResult(false, "ACP unavailable")
        override suspend fun discover(config: HarnessConnection, cwd: String) = if (config.connection is ExecutionConnection.Acp) executionFactory?.discover(config, cwd) else null
        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) =
            if (config.connection is ExecutionConnection.Remote) (remoteFactory ?: throw ServerException(ExecutionError.NoRemoteServers)).open(config, registration, state, broker, scope) else requireNotNull(executionFactory).open(config, registration, state, broker, scope)
        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding) =
            if (config.connection is ExecutionConnection.Remote) (remoteFactory ?: throw ServerException(ExecutionError.NoRemoteServers)).open(config, registration, binding) else requireNotNull(executionFactory).open(config, registration, binding)
    }
    private val executionManagement = Mutex()
    /** Told of every run, built-in or external, in the order registered at the end of assembly. */
    private val runObservers = RunObservers()
    val external = ExecutionBindings(executions, installedFactory, harness.log, executionStorage, readinessChanged = { catalogChanged() },
        toolCatalog = harness.composer::externalTools, policyCeiling = harness.composer::policyCeiling, policyAdmission = harness.composer::admitHarness)
    suspend fun persistExecutionAttachment(state: ExecutionState, data: AttachmentData): Attachment {
        external.currentStateOwner(state)
        require(attachmentMimeType(data.attachment.name) == data.attachment.mimeType) { "Output filename and MIME differ" }
        return harness.attachments.upload(UploadAttachmentParams(data.attachment.name, data.base64)).also {
            require(it.mimeType == data.attachment.mimeType) { "Stored output MIME differs" }
        }
    }
    val screenBudget = ScreenBudget()
    /** Opens each Session's harness session by its connection: the built-in one, or an installed one. */
    private val routedFactory = object : ExecutionFactory {
        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope) =
            if (config.connection is ExecutionConnection.BuiltIn) nativeFactory.open(config, registration, state, broker, scope) else installedFactory.open(config, registration, state, broker, scope)
        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding) =
            if (config.connection is ExecutionConnection.BuiltIn) nativeFactory.open(config, registration, binding) else installedFactory.open(config, registration, binding)
    }
    val runs = Runs(harness.log, scope, routedFactory, harness.sources.ids, runObservers, inboxJournal, remote = { _, session -> external.remotePort(session) }).also { external.runs = it }
    private val externalTurns = ExternalTurns(external, runs, harness.log, { harness.attachments.download(it) }) { agent -> executionManagement.withLock { external.create(agent, null) } }
    val devicePush = devicePush(auth, harness.serverId)
    val notifications = Notifications(harness, scope, runs::routine, { external.registrationOrArchived(AgentId(it))?.name }, devicePush)
    val workflows: Workflows = Workflows(harness, runs, scope, { hub.broadcast(WorkflowOperations.WorkflowsChanged, it) }, { hub.broadcast(WorkflowOperations.WorkflowRunChanged, it) }, stopSession = { dispatch.stop(it) }, wakeScheduler = { scheduler.wakeUp() }).also { harness.workflows = it }
    val scheduler: Scheduler = Scheduler(harness, runs, scope, onRan = { hub.broadcast(RoutineOperations.RoutineRan, it); notifications.routineRan(it) }, workflowTick = workflows::tick)
    val admin = Admin(harness, runs) { hub.broadcast(AgentOperations.AgentsChanged, it) }.also { harness.agentManagement = AgentManagement(harness, it) }
    private val reflectionReview = ReflectionReview(harness)
    val logins = ProviderLogins(harness.modelProviders, scope) { hub.broadcast(ProviderOperations.ProvidersChanged, it); hub.changedCapabilities() }
    private val reflector = Reflector(harness, scope, runs::isActive)
    private val externalExecution = ExternalExecution(harness, external, runs, externalTurns) { agent -> executionManagement.withLock { external.create(agent, null) } }
    val dispatch: AgentExecution = AgentExecution(executions, externalExecution, external,
        NativeExecution(harness, runs, scope, { admin.agent(it) }, { hub.capabilities }, reflector::ran, reported = { sessionId, text -> hub.notifyVoice(sessionId, text) }),
        executionManagement, runs, harness.log, harness, workflows::submitSurface, inboxJournal)
    val dispatcher = TaskDispatcher(harness, runs, scope)
    private val sessions = SessionService(harness, admin, external)
    private val routines = RoutineService(harness, admin, sessions) { hub.scheduling }
    val browserAccess = BrowserAccess(harness, executions, admin)
    val voice = VoiceService(harness, hub::changedCapabilities)
    val execution: ExecutionService = ExecutionService(harness, admin, executions, external, dispatch, executionManagement, installedFactory, remoteFactory, remoteLinks, RemoteInvites(remoteLinks, auth), name, { hub.capabilities }, { hub.sequence }) { catalog, agents ->
        hub.broadcast(ExecutionOperations.ExecutionCatalogChanged, catalog)
        hub.broadcast(AgentOperations.AgentsChanged, agents)
        hub.changedCapabilities()
    }
    private val subAgents = SubAgents(harness, dispatch, scope, execution::agents).also {
        harness.subAgents = it; dispatch.subAgents = it
    }
    private val teams = Teams(harness, dispatch, scope, dispatch::join, execution::agents) { hub.broadcast(TeamOperations.TeamChanged, it) }.also { teams ->
        harness.teams = teams
    }
    val services = ServerServices(harness, auth, admin, execution, dispatch, RemoteSessions(remoteLinks, execution::agents, dispatch, harness.log, harness.submissionReceipts, install = { agentId, sessionId, ceiling ->
        val agent = requireNotNull(harness.store.agents().firstOrNull { it.id == agentId } ?: external.registrationOrArchived(agentId)?.serverToolAgent())
        harness.updateSettings(agent, sessionId) { it.copy(policyCeiling = ceiling) }
    }) { params ->
        val agent = harness.store.agents().firstOrNull { it.id == params.agentId }
        val limit = params.ceiling
        Tolerance.of(limit.tolerance)
        limit.scopes.forEach { s -> s.tolerance?.let(Tolerance::of); ToolScope(s.names, s.groups, s.toolsets, s.tolerance?.let(Tolerance::of), s.ask) }
        val registration = external.registrationOrArchived(params.agentId)
        val config = registration?.let { executions.catalog().connections.firstOrNull { c -> c.config.id == it.connectionId }?.config }
        val settings = params.sessionId?.let { harness.store.session(params.agentId, it).settings }
        val mode = config?.let { c -> executions.catalog().connections.firstOrNull { it.config.id == c.id }?.capabilities?.options
            ?.firstOrNull { it.category == HarnessOptionCategory.MODE }?.let { settings?.harnessOptions?.get(c.id)?.get(it.id) ?: it.current } }
        val gates = config?.let { installedFactory.gates(it, mode) }
        val enforceable = agent != null || gates != null && gates.unproven.isEmpty() && !gates.hasTools
        val existing = params.sessionId?.let { harness.store.session(params.agentId, it).settings.policyCeiling }
        RemotePolicyConfirmation(limit, enforceable && (params.sessionId == null || existing == limit))
    }, sessions, teams, routines, workflows, browserAccess, voice, reflectionReview, logins, notifications, harness.log, harness.knowledge, harness.tasks, harness.artifacts, harness.mcp, harness.secrets, harness.computers, harness, prepareAttachment, hub::changedCapabilities)

    init {
        runObservers.register(subAgents.observer, teams.observer, dispatch.observer)
        harness.browser?.authorize { owner ->
            throwing<ServerError, Unit> {
                val agent = browserAccess.validate(owner)
                if ("browser" !in agent.config.tools) raise(BrowserError.Disabled)
            }
        }
        harness.log.executionMetadata = { info -> if (external.owns(info.id)) info.copy(legacyOrder = external.record(info.id).legacyOrder) else info }
        harness.log.onDelete = { agent, id -> dispatch.delete(agent, id); harness.forgetSettings(id) }
        harness.settingsPolicy = { agent, id, settings -> external.clampModes(agent, settings, id) }
        harness.settingsCommit = { _, id, old, new, commit -> external.commitSettings(id, old, new, commit) }
        harness.settingsChanged = { _, id, old, new -> external.applyOptions(id, old, new) }; harness.computers.browserService = { harness.browser }; harness.devices.paired = auth::toolDevices; harness.computers.paired = auth::toolDevices
    }

    private suspend fun catalogChanged() { execution.catalogChanged() }
}
