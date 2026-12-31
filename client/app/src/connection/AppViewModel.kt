package kinuvo.app.connection

import kinuvo.app.device.*
import kinuvo.app.board.*
import kinuvo.app.session.*
import kinuvo.app.agent.*
import kinuvo.app.routine.*
import kinuvo.app.navigation.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kinuvo.client.ConnectionState
import kinuvo.client.KinuvoClient
import kinuvo.client.AuthException
import kinuvo.client.userMessage
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.operation.Operation
import kinuvo.protocol.device.*
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.protocol.routine.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.usage.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kinuvo.sources.Sources
import kinuvo.sources.system
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

private val ConnectTimeout = 15.seconds

sealed interface Connection {
    data class Connecting(val server: Server? = null) : Connection
    data class Ready(val client: KinuvoClient, val server: Server) : Connection
    data class Unpaired(val error: String? = null, val server: Server.Remote? = null) : Connection
}

/**
 * Everything app-wide the UI shows. [agentId] is the Agent the shell shows; [sessions] mirrors the [SessionRepository]:
 * session lists and finished marks; [pairing] is set when the connected Server can pair other Devices; [capabilities]
 * are the connected Server's features; [routines] mirrors the [RoutineRepository] for the Agents shown. With [home], the
 * shell's column lists Home's destinations instead of [agentId]'s Sessions. While a Server isn't [online], what's shown is
 * what this Device last saw of it, current as of [syncedAt] (epoch milliseconds).
 */
data class AppState(
    val pairingRequired: Boolean = false,
    val connection: Connection = Connection.Connecting(),
    val servers: List<Server> = emptyList(),
    val agents: List<AgentInfo> = emptyList(),
    val agentId: AgentId? = null,
    val home: Boolean = false,
    val sessions: RepositoryState = RepositoryState(),
    val usage: Usage? = null,
    val pairing: PairingInfo? = null,
    val pendingPair: PairLink? = null,
    /** How many pairing links the app was opened with, so opening the same one again fills the form again. */
    val pairLinks: Int = 0,
    val pairingBase: String? = null,
    val pairingError: String? = null,
    val devices: DevicesState = DevicesState(),
    val notice: String? = null,
    val capabilities: ServerCapabilities? = null,
    val routines: Map<AgentId, List<Routine>> = emptyMap(),
    val onboarding: Boolean = false,
    /** Counts Device resets, so each first run starts its onboarding over. */
    val firstRun: Int = 0,
    /** The Server to go back to when adding another one is cancelled. */
    val returnTo: Server? = null,
    /** Whether the embedded Server is reachable from other Devices; null when it can't be. */
    val sharing: Boolean? = null,
    val sharingOptions: Map<SharingOption, SharingState> = emptyMap(),
    val sharesInBackground: Boolean = true,
    val tailcatSupported: Boolean = false,
    val online: Boolean = false,
    val agentsLoaded: Boolean = false,
    val syncedAt: Long? = null,
    /** The connected Server's catalog, as of the last connect; kept while offline. */
    val catalog: ConnectionDescription? = null,
)

/** Whether this Device may call [operation] on the Server, per its catalog; true until one arrives. */
fun AppState.allows(operation: Operation<*, *>): Boolean =
    catalog?.let { c -> c.operations.any { it.name == operation.name && c.granted.containsAll(it.capabilities) } } ?: true

/** Whether this Device may change the Server's settings; true until its catalog arrives. */
val AppState.management: Boolean get() = catalog?.management ?: true

/** App-scoped: owns the Server connection so it outlives screens and configuration changes. */
class AppViewModel(
    private val servers: Servers,
    private val device: Device,
    private val owner: ConnectedServer,
    private val deviceAccess: DeviceAccess,
    private val cache: ClientCache = ClientCache.None,
    private val notificationPermission: NotificationPermission = NotificationPermission.None,
    private val uiCatalogs: List<UiCatalog> = emptyList(),
    private val dispatcher: CoroutineDispatcher = Sources.system().dispatchers.default,
) : ViewModel() {
    private val repo get() = owner.sessions
    private val routines get() = owner.routines
    private val devices get() = owner.devices
    val serverLifetime get() = owner.generation
    private val initialServers = runCatching { servers.all to servers.current }
    val state: StateFlow<AppState>
        field = MutableStateFlow(AppState(sharingOptions = sharingStates(), sharesInBackground = servers.sharesInBackground, tailcatSupported = servers.tailcatSupported, servers = initialServers.getOrNull()?.first.orEmpty(), agentId = servers.lastView?.agentId, onboarding = !servers.onboardingComplete))

    /** Where the app opens: the last view when there's a Server to reconnect to. */
    val startRoute: Route = if (initialServers.getOrNull()?.second != null) lastView() else Route.Connect

    fun lastView(): Route.Chat = Route.chat(servers.lastView)

    private val connected get() = state.value.connection as? Connection.Ready
    private val currentServer get() = when (val connection = state.value.connection) {
        is Connection.Ready -> connection.server
        is Connection.Connecting -> connection.server
        is Connection.Unpaired -> connection.server
    }
    private var connecting: Job? = null
    /** Each Server's open routes by Agent, slots included, so reconnecting keeps new-Session drafts reachable. */
    private val serverViews = mutableMapOf<String?, MutableMap<AgentId, Route.Chat>>()
    private var viewsServer = initialServers.getOrNull()?.second?.let(servers::idOf)
    private val views get() = serverViews.getOrPut(viewsServer) { servers.lastView?.let { mutableMapOf(it.agentId to Route.chat(it)) } ?: mutableMapOf() }
    private val drafts = mutableMapOf<String, String>()
    private var selecting: Job? = null
    private var selection = 0L
    private var watching: Job? = null

    fun finishOnboarding() {
        servers.onboardingComplete = true
        state.update { it.copy(onboarding = false) }
    }

    init {
        state.update { it.copy(pairingRequired = servers.pairingRequired) }
        if (state.value.onboarding) servers.onboardingComplete = false
        initialServers.getOrNull()?.second?.takeUnless { state.value.onboarding && it !is Server.Remote }?.let(::use)
            ?: state.update { it.copy(connection = Connection.Unpaired(initialServers.exceptionOrNull()?.message ?: "Pair this Device again to use the HTTP Server address".takeIf { servers.pairingRequired })) }
        viewModelScope.launch { repo.state.collect { r -> state.update { it.copy(sessions = r) } } }
        viewModelScope.launch { routines.state.collect { r -> state.update { it.copy(routines = r) } } }
        viewModelScope.launch { devices.state.collect { d -> state.update { it.copy(devices = d) } } }
        viewModelScope.launch { pendingPairLink.collect { link ->
            if (link != null) { pendingPairLink.value = null; openPairLink(link) }
        } }
        viewModelScope.launch { pendingServerLink.collect { link ->
            if (link != null) { pendingServerLink.value = null; openChat(link) }
        } }
    }

    /** Opens [link]'s Session, first switching to the saved Server it names when another one is selected. */
    fun openChat(link: ChatLink) {
        val server = link.serverId?.let(servers::find)
        if (server != null && server.key != currentServer?.key) use(server)
        pendingLink.value = Route.Chat(link.agentId, link.sessionId)
    }

    fun pair(url: String, code: String, name: String = "") {
        Links.parsePair(url)?.let { pair(it.server, it.code, name); return }
        if (Links.isTailcatInvite(url.trim())) { pairTailcat(url.trim(), name); return }
        val normalized = try { normalizeUrl(url) } catch (e: IllegalArgumentException) {
            state.update { it.copy(connection = Connection.Unpaired(e.userMessage)) }; return
        }
        connect(Server.Remote(normalized, name = name.trim().ifEmpty { null }), code.trim())
    }

    fun pairTailcat(invite: String, name: String = "") {
        disconnect()
        state.update { it.copy(connection = Connection.Connecting()) }
        connecting = viewModelScope.launch {
            val paired = try { servers.pairTailcat(invite.trim(), device.name, name.trim().ifEmpty { null }) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { state.update { it.copy(connection = Connection.Unpaired(e.userMessage)) }; return@launch }
            open(paired.server, paired.code)
        }
    }

    fun openPairLink(link: PairLink) {
        state.update { it.copy(pairLinks = it.pairLinks + 1) }
        if (Links.isTailcatInvite(link.server)) {
            if (!servers.tailcatSupported) {
                disconnect()
                state.update { it.copy(connection = Connection.Unpaired("Tailcat connections are not supported on this platform yet")) }
                return
            }
            disconnect()
            state.update { it.copy(connection = Connection.Unpaired(), pendingPair = link) }
            return
        }
        val url = runCatching { normalizeUrl(link.server) }.getOrNull() ?: return
        val known = runCatching { servers.all }.getOrDefault(state.value.servers).filterIsInstance<Server.Remote>().firstOrNull { it.url == url && it.token != null }
        if (known != null) {
            state.update { it.copy(pendingPair = link) }
            use(known)
            return
        }
        disconnect()
        state.update { it.copy(connection = Connection.Unpaired(), pendingPair = link) }
    }

    fun rename(server: Server.Remote, name: String) {
        val renamed = servers.rename(server, name)
        val ready = connected
        state.update { it.copy(servers = servers.all, connection = if (ready?.server?.key == server.key) ready.copy(server = renamed) else it.connection) }
    }

    fun selectPairingBase(base: String) {
        if (base !in state.value.pairing?.bases.orEmpty()) return
        state.value.capabilities?.serverId?.let { servers.setPairingBase(it, base) }
        state.update { it.copy(pairingBase = base) }
    }

    fun dismissNotice() { state.update { it.copy(notice = null) } }

    fun acknowledgePairingRequired() {
        servers.acknowledgePairingRequired()
        state.update { it.copy(pairingRequired = false) }
    }

    fun forget(server: Server.Remote) = viewModelScope.launch {
        val ready = connected
        var temporary: KinuvoClient? = null
        val revoked = server.token == null || withTimeoutOrNull(3.seconds) {
            try {
                val client = ready?.client?.takeIf { ready.server.key == server.key } ?: servers.endpoint(server).let { endpoint -> KinuvoClient(endpoint.url, device.name, token = endpoint.token, transport = endpoint.transport?.invoke(), dispatcher = dispatcher).also { temporary = it; it.connect() } }
                client.call(DeviceOperations.Paired, Unit).firstOrNull { it.current }?.let { client.call(DeviceOperations.Revoke, DeviceRef(it.id)) }
                true
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            finally { temporary?.close() }
        } == true
        val leaving = currentServer?.key == server.key
        if (leaving) disconnect()
        val id = servers.idOf(server)
        servers.forget(server)
        id?.let { cache.remove(it); serverViews.remove(it) }
        state.update { it.copy(servers = servers.all, notice = if (revoked) null else "Forgotten here; still paired on the server") }
        if (leaving) {
            servers.all.firstOrNull { it is Server.Embedded }?.let(::use)
                ?: state.update { it.copy(connection = Connection.Unpaired()) }
        }
    }

    fun revokeDevice(target: PairedDeviceInfo) {
        val ready = connected ?: return
        viewModelScope.launch {
            try {
                connectedCall(ready) { it.call(DeviceOperations.Revoke, DeviceRef(target.id)) }
                if (target.current && ready.server is Server.Remote) {
                    val saved = servers.all.filterIsInstance<Server.Remote>().firstOrNull { it.key == ready.server.key }
                    if (saved != null && (saved.token == ready.server.token || saved.token == null)) {
                        servers.idOf(saved)?.let { cache.remove(it) }
                        val unpaired = servers.unpair(saved)
                        if (currentServer?.key == saved.key) {
                            disconnect()
                            state.update { it.copy(connection = Connection.Unpaired("This Device was unpaired by the Server. Pair it again.", unpaired), servers = servers.all, pendingPair = null) }
                        }
                        state.update { it.copy(servers = servers.all) }
                    }
                }
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { currentCoroutineContext().ensureActive(); state.update { it.copy(notice = userMessage(e.message) ?: "Couldn't revoke Device") } }
        }
    }

    fun rotateToken() {
        val ready = connected ?: return
        viewModelScope.launch {
            try {
                connectedCall(ready) { it.rotateToken() }
                val result = requireNotNull(ready.client.lastConnect)
                val saved = servers.remember(ready.server, requireNotNull(ready.client.token), result.capabilities.serverId, result.serverName)
                state.update { it.copy(connection = if (connected?.client === ready.client) Connection.Ready(ready.client, saved) else it.connection,
                    servers = servers.all, notice = "Device credential rotated") }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { currentCoroutineContext().ensureActive(); state.update { it.copy(notice = userMessage(e.message) ?: "Couldn't rotate Device credential") } }
        }
    }

    private suspend fun <T> connectedCall(ready: Connection.Ready, block: suspend (KinuvoClient) -> T): T = owner.call {
        if (it !== ready.client) throw CancellationException("Server changed")
        block(it)
    }

    fun use(server: Server) = connect(server)

    /** Opens or closes the embedded Server to other Devices, then reconnects so pairing shows or hides. */
    fun share(enabled: Boolean) {
        val sharing = servers.sharing ?: return
        viewModelScope.launch {
            try { sharing.share(enabled); connect(Server.Embedded) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { state.update { it.copy(notice = userMessage(e.message) ?: "Couldn't change sharing") } }
        }
    }

    fun share(option: SharingOption, enabled: Boolean) = changeSharing(option) { it.share(enabled) }

    fun resetSharing(option: SharingOption) = changeSharing(option) { it.reset() }

    fun shareTailcat(enabled: Boolean) = share(SharingOption.Tailcat, enabled)
    fun resetTailcat() = resetSharing(SharingOption.Tailcat)

    private fun sharingStates() = servers.sharingOptions.mapValues { it.value?.state ?: SharingState.Unavailable }

    private fun changeSharing(option: SharingOption, action: suspend (ServerSharing) -> Unit) {
        val control = servers.sharingOptions[option] ?: return
        if (state.value.sharingOptions[option] == SharingState.Starting) return
        state.update { it.copy(sharingOptions = it.sharingOptions + (option to SharingState.Starting)) }
        viewModelScope.launch {
            try {
                action(control)
                state.update { it.copy(sharingOptions = sharingStates(), sharing = servers.sharing?.enabled) }
                // Pairing is a capability read at connect, so reconnect for Add a device to show or hide.
                if (connected?.server == Server.Embedded) connect(Server.Embedded) else refreshPairing()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { state.update { it.copy(sharingOptions = sharingStates() + (option to SharingState.Error(e.userMessage))) } }
        }
    }

    fun addServer() {
        val current = connected?.server
        disconnect()
        state.update { it.copy(connection = Connection.Unpaired(), pendingPair = null, returnTo = current) }
    }

    fun cancelAddServer() {
        state.value.returnTo?.let(::use)
    }

    /** Re-reads the pairing details, e.g. because the code rotated. */
    fun refreshPairing(regenerate: Boolean = false) = requestPairing(regenerate, false)

    fun managementPairing() = requestPairing(true, true)

    private fun requestPairing(regenerate: Boolean, management: Boolean) {
        val ready = connected ?: return
        viewModelScope.launch {
            try {
                val endpoint = servers.endpoint(ready.server)
                val info = pairingInfo(endpoint.url, connectedCall(ready) { it.call(DeviceOperations.Pairing, PairingParams(regenerate, management)) })
                if (connected?.client !== ready.client) return@launch
                val selected = state.value.pairingBase ?: state.value.capabilities?.serverId?.let(servers::pairingBase)
                state.update { it.copy(pairing = info, pairingBase = selected?.takeIf { it in info.bases } ?: info.bases.firstOrNull(), pairingError = null) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { currentCoroutineContext().ensureActive(); if (connected?.client === ready.client) state.update { it.copy(pairingError = e.userMessage) } }
        }
    }

    /** [route] with the Agent the shell shows when it has none, e.g. a shortcut's new Session. */
    fun withShownAgent(route: Route.Chat) =
        if (route.agentId != null) route else route.copy(agentId = state.value.agentId ?: state.value.agents.firstOrNull()?.id)

    /** The Session last shown for [agentId], or a new one. */
    fun lastView(agentId: AgentId) = views[agentId] ?: Route.Chat(agentId)

    /** A Session's unsent text, kept per Server and Session, or per screen until a new Session has an ID. */
    fun draft(route: Route.Chat): String = drafts[draftKey(route)] ?: drafts[route.slot].orEmpty()
    fun saveDraft(route: Route.Chat, text: String) {
        drafts.remove(route.slot)
        if (text.isEmpty()) drafts.remove(draftKey(route)) else drafts[draftKey(route)] = text
    }

    private fun draftKey(route: Route.Chat) = route.sessionId?.let { "${currentServer?.key}/${route.agentId}/$it" } ?: route.slot

    /** Called only by the navigation host for its active destination, including Back. */
    fun showView(route: Route) {
        selecting?.cancel()
        selection++
        if (route !is Route.Chat) repo.leaveView()
        if (route is Route.Chat && !state.value.onboarding) notificationPermission.request()
        if (route is Route.Chat) route.agentId?.let { id ->
            servers.lastView = LastView(id, route.sessionId)
            views[id] = route
            showAgent(id)
        }
        if (route.home) showHome()
    }

    /** Lists Home's destinations in the shell's column; the shown Agent stays selected for its return. */
    fun showHome() = state.update { it.copy(home = true) }

    /** An unresolved active screen must not replace a newer Agent selection. */
    fun resolveView(requested: Route.Chat, resolved: Route.Chat): Route.Chat? = resolved.takeIf {
        requested.agentId == state.value.agentId || requested.agentId == null && selecting?.isActive != true
    }

    /**
     * Selects the shell Agent and decides which Session the host should show: the one it last showed for [agentId], or
     * its latest. On [compact] layouts other screens stay open until a Session is picked from the column.
     */
    fun selectAgent(agentId: AgentId, current: Route?, compact: Boolean, onOpen: (Route.Chat) -> Unit) {
        val previous = state.value.agentId
        selecting?.cancel()
        val request = ++selection
        showAgent(agentId)
        if (compact) {
            if (current == null || current is Route.Chat && current.agentId != agentId) onOpen(lastView(agentId))
        } else if (agentId != previous || current !is Route.Chat || current.agentId != agentId) {
            views[agentId]?.let { return onOpen(it) }
            val lifetime = serverLifetime
            selecting = viewModelScope.launch {
                val session = latestSession(agentId)
                if (selection == request && serverLifetime == lifetime) onOpen(Route.Chat(agentId, session))
            }
        }
    }

    /** Shows [agentId] in the shell, loading its Sessions' first page and Routines once. */
    fun showAgent(agentId: AgentId) {
        state.update { it.copy(agentId = agentId, home = false) }
        repo.showAgent(agentId)
        if (agentId !in state.value.routines && state.value.agents.none { it.id == agentId && it.external }) routines.load(agentId)
    }

    fun loadMoreSessions(agentId: AgentId) = repo.loadSessions(agentId, more = true)

    fun settle(sessionId: SessionId, settled: Boolean) = repo.settle(sessionId, settled)

    /** The model provider [agentId] uses, empty until its settings load. */
    suspend fun provider(agentId: AgentId): String {
        if (owner.config.state.value[agentId]?.details == null) owner.config.loadDetails(agentId).join()
        return owner.config.state.value[agentId]?.details?.settings?.provider.orEmpty()
    }

    /** Starts a Session with [agentId] by sending [text]; returns its ID, or null when it couldn't. */
    suspend fun quickSend(agentId: AgentId, text: String): SessionId? =
        catching { owner.run { repo.createSession(agentId).id.also { repo.send(agentId, it, text) } } }.getOrNull()

    /** Offline, the latest one this Device saw. */
    private suspend fun latestSession(agentId: AgentId): SessionId? =
        catching { owner.call { it.call(SessionOperations.List, SessionsParams(agentId, limit = 1)).sessions.firstOrNull()?.id } }
            .getOrElse { state.value.sessions.lists[agentId]?.sessions?.filter { it.routine == null }?.maxByOrNull { it.createdAt ?: 0 }?.id }

    private fun connect(server: Server, code: String? = null) {
        disconnect()
        state.update { it.copy(connection = Connection.Connecting(server)) }
        connecting = viewModelScope.launch { open(server, code) }
    }

    /** Opens [server]; with a [Snapshot] of it, shows that right away and keeps trying to reach it. */
    private suspend fun open(server: Server, code: String?) = withContext(Dispatchers.Main.immediate) {
        var active = server
        var client: KinuvoClient? = null
        var snapshot: Snapshot? = null
        try {
            val endpoint = servers.endpoint(server)
            var accessKey = endpoint.url
            currentCoroutineContext().ensureActive()
            client = KinuvoClient(endpoint.url, device.name, token = endpoint.token, pairingCode = code, timeZone = device.timeZone,
                deviceTools = { deviceAccess.tools(accessKey) }, uiCatalogs = uiCatalogs, deviceRead = { deviceAccess.read(accessKey, it) },
                computer = { deviceAccess.act(accessKey, it) }, transport = endpoint.transport?.invoke(), dispatcher = dispatcher)
            owner.open(client, endpoint.url, servers.idOf(server))
            snapshot = if (code == null) servers.idOf(server)?.let { cacheFor(server).read(it) } else null
            currentCoroutineContext().ensureActive()
            if (snapshot != null) {
                owner.restore(snapshot)
                // Views saved while the cached Server shows must land on it, not the previous one.
                servers.select(active)
                restoreViews()
                ready(client, active, snapshot)
                owner.run { client.connect(retry = true) }
            } else withTimeoutOrNull(ConnectTimeout) { owner.run { client.connect() } } ?: error("Timed out connecting to ${server.label}")
            currentCoroutineContext().ensureActive()
            if (owner.client !== client) throw CancellationException("Server changed")
            client.lastConnect?.let { result -> active = servers.remember(active, requireNotNull(client.token), result.capabilities.serverId, result.serverName) }
            if (code != null) servers.acknowledgePairingRequired()
            if (active.key != server.key) accessKey = active.key
            deviceAccess.attach(accessKey, client)
            if (active.key != server.key) client.updateDeviceTools()
            servers.select(active)
            if (snapshot == null) restoreViews()
        } catch (e: Exception) {
            client?.close()
            currentCoroutineContext().ensureActive()
            if (e is CancellationException) throw e
            watching?.cancel()
            owner.close()
            if (e is AuthException) servers.idOf(server)?.let { cacheFor(server).remove(it) }
            if (e is AuthException && server is Server.Remote && server.token != null) runCatching { active = servers.unpair(server) }
            val saved = runCatching { servers.all }.getOrDefault(state.value.servers)
            state.update { it.cleared().copy(connection = Connection.Unpaired(e.userMessage, active as? Server.Remote), servers = saved) }
            return@withContext
        }
        if (snapshot == null) ready(client, active, null)
    }

    private fun restoreViews() {
        viewsServer = runCatching { servers.current }.getOrNull()?.let(servers::idOf)
        state.update { it.copy(agentId = servers.lastView?.agentId) }
    }

    private fun ready(client: KinuvoClient, server: Server, snapshot: Snapshot?) {
        if (owner.client !== client) return
        state.update {
            it.copy(connection = Connection.Ready(client, server), pairingRequired = servers.pairingRequired, servers = servers.all, usage = client.lastConnect?.usage, pendingPair = null, returnTo = null,
                capabilities = client.lastConnect?.capabilities ?: snapshot?.capabilities, sharing = servers.sharing?.enabled, sharingOptions = sharingStates(),
                agents = snapshot?.agents ?: it.agents, syncedAt = snapshot?.syncedAt, catalog = client.catalog.value)
        }

        if (!owner.activate(client)) return
        if (state.value.onboarding && (server is Server.Remote || client.lastConnect?.management == false)) finishOnboarding()
        watching = owner.scope.launch {
            launch { client.events(ProviderOperations.Usage).collect { u -> state.update { it.copy(usage = u) } } }
            launch { client.events(AgentOperations.AgentsChanged).collect(::setAgents) }
            launch { client.events(DeviceOperations.DevicesChanged).collect { state.update { it.copy(pairing = null) } } }
            launch { save(cacheFor(server)) }
            launch { client.refreshes { refreshAgents() } }
            launch { client.catalog.filterNotNull().collect { c -> state.update { it.copy(catalog = c) } } }
            client.state.collect {
                state.update { s -> s.copy(online = it is ConnectionState.Connected) }
                if (it is ConnectionState.Disconnected && it.rejected) {
                    val remote = connected?.server as? Server.Remote ?: return@collect
                    val unpaired = servers.unpair(remote)
                    servers.idOf(remote)?.let { cache.remove(it) }
                    disconnect()
                    state.update { s -> s.copy(connection = Connection.Unpaired("This Device was unpaired by the Server. Pair it again.", unpaired), servers = servers.all, pendingPair = null) }
                    return@collect
                }
                if (it !is ConnectionState.Connected) return@collect
                client.lastConnect?.let { result ->
                    val current = connected?.server ?: return@let
                    val remembered = servers.remember(current, requireNotNull(client.token), result.capabilities.serverId, result.serverName)
                    state.update { s -> s.copy(connection = Connection.Ready(client, remembered), servers = servers.all, capabilities = result.capabilities, usage = s.usage ?: result.usage) }
                }
            }
        }
    }

    /** While online, saves what's shown once it settles for a second. */
    private suspend fun save(cache: ClientCache) {
        if (cache === ClientCache.None) return
        combine(state, owner.board.state) { s, board -> s to board }
            .filter { (s, _) -> s.online && s.connection is Connection.Ready }
            .map { (s, board) -> Snapshot(0, agents = s.agents, capabilities = s.capabilities, lists = s.sessions.lists, sessions = owner.sessions.saved(),
                routines = s.routines, taskLists = board.lists, tasks = board.tasks) }
            .distinctUntilChanged()
            .collectLatest { snapshot ->
                delay(1.seconds)
                val key = snapshot.capabilities?.serverId ?: return@collectLatest
                val now = Clock.System.now().toEpochMilliseconds()
                cache.write(key, snapshot.copy(syncedAt = now))
                state.update { it.copy(syncedAt = now) }
            }
    }

    private fun cacheFor(server: Server) = if (server is Server.Embedded) ClientCache.None else cache

    /** Drops every Server's saved data on this Device; what's on screen stays until the app reloads it. */
    fun clearCache() = viewModelScope.launch {
        cache.clear()
        state.update { it.copy(notice = "Cached data cleared") }
    }

    /** Removes everything this app keeps on this Device (Servers, their credentials, preferences, cached data) and starts over. */
    fun resetDevice() = viewModelScope.launch {
        disconnect()
        cache.clear()
        try { servers.reset() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            state.update { it.copy(notice = userMessage(e.message) ?: "Couldn't reset this device") }
            return@launch
        }
        deviceAccess.reset()
        serverViews.clear()
        drafts.clear()
        state.value = AppState(sharingOptions = sharingStates(), sharesInBackground = servers.sharesInBackground, tailcatSupported = servers.tailcatSupported, servers = runCatching { servers.all }.getOrDefault(emptyList()), connection = Connection.Unpaired(), onboarding = true, firstRun = state.value.firstRun + 1)
    }

    private fun disconnect() {
        selecting?.cancel()
        selection++
        connecting?.cancel()
        watching?.cancel()
        owner.close()
        // Never leave Ready behind a closed Server: screens built from it would find no client.
        state.update { it.cleared().copy(connection = Connection.Connecting()) }
    }

    private fun AppState.cleared() = copy(agentId = null, agents = emptyList(), sessions = RepositoryState(), routines = emptyMap(), devices = DevicesState(), usage = null,
        pairing = null, pairingBase = null, pairingError = null, capabilities = null, online = false, agentsLoaded = false, syncedAt = null, catalog = null)

    private suspend fun refreshAgents() {
        if (connected == null) return
        catching { owner.call { it.call(AgentOperations.List, Unit) } }.onSuccess(::setAgents)
    }

    /** Loads every Agent's first page of Sessions too, so the rail can mark the ones with news. */
    private fun setAgents(all: List<AgentInfo>) {
        // A deleted external Agent's registration is only archived on the Server; it's gone for the user.
        val agents = all.filter { it.readiness.reasonCode != "archived" }
        state.update { it.copy(agents = agents, agentsLoaded = true) }
        repo.retainAgents(agents.map { it.id }.toSet())
        agents.filter { it.id !in state.value.sessions.lists }.forEach { repo.loadSessions(it.id) }
        // Home lists every Agent's next and latest runs.
        agents.filter { !it.external && it.id !in state.value.routines }.forEach { routines.load(it.id) }
    }

    override fun onCleared() {
        disconnect()
    }
}
