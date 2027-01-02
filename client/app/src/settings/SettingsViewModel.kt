package kinuvo.app.settings

import kinuvo.app.agent.*
import kinuvo.client.userMessage
import kinuvo.app.connection.*
import kinuvo.app.routine.*
import kinuvo.app.navigation.*

import kinuvo.client.DisconnectedException

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.board.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.mcp.*
import kinuvo.protocol.model.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.secret.*
import kinuvo.protocol.service.*
import kinuvo.protocol.plugin.ApprovePluginParams
import kinuvo.protocol.session.*
import kinuvo.protocol.skill.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

/**
 * [routines] is null until they first load; [runs] are the open Routine's latest Sessions, [skill] the open Skill and
 * [mcpTest] the last test of the open MCP server.
 */
data class SettingsState(
    val route: Route.Settings,
    val config: AgentConfig = AgentConfig(),
    val routines: List<Routine>? = null,
    val routinesError: String? = null,
    val runs: List<SessionInfo> = emptyList(),
    val skill: SkillDetails? = null,
    val mcpTest: McpTestResult? = null,
    /** The last test of the Workspace's exec settings. */
    val execTest: ExecTestResult? = null,
    val testing: Boolean = false,
    /** The MCP sign-in page open in a browser, until it comes back or its URL is pasted. */
    val signInUrl: String? = null,
    val tasks: TasksSetup? = null,
    /** The lists of each task provider, as loaded for the Tasks section. */
    val providerLists: Map<String, List<TaskListInfo>> = emptyMap(),
    val knowledge: KnowledgeSetup? = null,
    /** The last test of the Knowledge settings form. */
    val knowledgeTest: KnowledgeTestResult? = null,
    val providers: List<ProviderInfo>? = null,
    /** The device code of the provider sign-in in progress, by provider. */
    val deviceCode: Pair<String, DeviceCode>? = null,
    val providerSignIn: ProviderSignInState? = null,
    /** The Server's password managers, null until loaded. */
    val secrets: List<SecretProviderStatus>? = null,
    /** Names under each browsed path (scheme first, then vault and item), for picking a Secret reference. */
    val secretEntries: Map<List<String>, List<SecretEntry>> = emptyMap(),
    /** Web search and notification settings, as loaded for their sections. */
    val services: Map<ServiceKind, ServiceSetup> = emptyMap(),
    /** The last test of a service's settings form. */
    val serviceTest: ServiceTestResult? = null,
    val imageModel: ProviderModelRef? = null,
    val models: ModelsCatalog = ModelsCatalog(),
    /** Every Agent's config, for the Tools & MCP section. */
    val configs: Map<AgentId, AgentConfig> = emptyMap(),
    /** The rules every Agent follows; null until loaded. */
    val serverRules: TrustRules? = null,
    val saved: Boolean = false,
    val errors: List<String> = emptyList(),
    /** The saved Server open in Connection, by key; null for the connected one. */
    val server: String? = route.item.takeIf { route.section == SettingsSection.Connection },
    val harnesses: HarnessesState = HarnessesState(),
    /** The open ACP command form, the form linking another Server, and the one sharing Agents with another Server. */
    val acp: AcpForm? = null,
    /** The open native Claude Code or Codex form. */
    val native: NativeForm? = null,
    val link: LinkForm = LinkForm(),
    val share: ShareForm = ShareForm(),
    /** The link codes this Server has made, without the codes; null until loaded. */
    val grants: List<ExposureGrant>? = null,
) {
    val imageModels get() = models.providers.flatMap { provider ->
        provider.models.filter { "image" in it.output.orEmpty() }.map { ProviderModelRef(provider.id, it.id) }
    }
    val automaticImageModel get() = models.imageModels().firstOrNull()
    val routine get() = routines?.firstOrNull { it.id == route.item }
}

/** The Harnesses section's [Route.Settings.item]s for linking another Server and sharing Agents with one. */
const val LinkItem = "+link"
const val ShareItem = "+share"
const val ClaudeCodeItem = "+claude-code"
const val CodexItem = "+codex"

/** A Skill's or MCP server's [Route.Settings.item]; the same name can be the Agent's and shared. */
fun itemKey(scope: ConfigScope, name: String) = "${scope.name}/$name"

fun parseItem(item: String?): Pair<ConfigScope, String>? {
    val (scope, name) = item?.split("/", limit = 2)?.takeIf { it.size == 2 } ?: return null
    return ConfigScope.entries.firstOrNull { it.name == scope }?.let { it to name }
}

/** One Agent's settings screen: its settings, Routines, Skills and MCP servers, kept current by the repositories. */
class SettingsViewModel(
    private val routinesRepo: RoutineRepository,
    private val config: ConfigRepository,
    private val browser: OAuthBrowser,
    route: Route.Settings,
) : ViewModel() {
    val state: StateFlow<SettingsState>
        field = MutableStateFlow(SettingsState(route))
    private val agentId = route.agentId
    private var listsJob: Job? = null
    private var signInJob: Job? = null

    fun pickServer(key: String) = state.update { it.copy(server = key) }

    init {
        config.connection.bind(viewModelScope)
        routinesRepo.load(agentId)
        config.load(agentId)
        viewModelScope.launch { routinesRepo.errors.collect { errors -> state.update { it.copy(routinesError = errors[agentId]) } } }
        viewModelScope.launch { config.connected.collect { if (it) loadModels() } }
        viewModelScope.launch {
            config.providers.collect { p ->
                state.update { s -> s.copy(providers = p, deviceCode = s.deviceCode?.takeIf { (id) -> p?.firstOrNull { it.id == id }?.let { it.account?.signedIn != true && it.error == null } == true }) }
                if (p != null) loadModels()
            }
        }
        viewModelScope.launch { routinesRepo.state.map { it[agentId] }.distinctUntilChanged().collect { r -> state.update { it.copy(routines = r) } } }
        viewModelScope.launch { config.state.map { it[agentId] ?: AgentConfig() }.distinctUntilChanged().collect { c -> state.update { it.copy(config = c) } } }
        if (route.section == SettingsSection.Hub) viewModelScope.launch { config.state.collect { all -> state.update { it.copy(configs = all) } } }
        viewModelScope.launch {
            state.map { it.routine?.let { r -> Triple(r.id, r.lastRunAt, r.lastStatus) } }.distinctUntilChanged().collect { key ->
                val runs = key?.let { (id) -> catching { routinesRepo.runs(agentId, id) }.getOrNull() }.orEmpty()
                state.update { it.copy(runs = runs) }
            }
        }
        // Server-wide settings load once connected, and again after a reconnect if they hadn't loaded.
        if (route.section?.server == true) viewModelScope.launch {
            config.connected.collect { if (it && state.value.tasks == null && state.value.knowledge == null && state.value.secrets == null && state.value.services.isEmpty() && state.value.serverRules == null) reloadServer() }
        }
        viewModelScope.launch {
            var checked = false
            config.connection.harnesses.state.collect { h ->
                state.update { s ->
                    val opening = s.acp == null && s.native == null && route.editing && route.section == SettingsSection.Harnesses
                    val existing = h.connections?.firstOrNull { it.config.id == route.item }
                    val cli = existing?.kind?.takeIf { it.cli } ?: when (route.item) { ClaudeCodeItem -> ExecutionKind.ClaudeCode; CodexItem -> ExecutionKind.Codex; else -> null }
                    when {
                        opening && cli != null && h.connections != null -> s.copy(harnesses = h, native = existing?.let(NativeForm::of) ?: NativeForm.new(cli, h.connections.orEmpty()))
                        opening && (route.item == null || existing != null) -> s.copy(harnesses = h, acp = existing?.let(AcpForm::of) ?: AcpForm())
                        else -> s.copy(harnesses = h)
                    }
                }
                // Checking sends no prompt, so a form opens with its state and models already on the way.
                if (!checked && state.value.native != null) {
                    checked = true
                    checkNative()
                }
            }
        }
        val skill = parseItem(route.item).takeIf { route.section == SettingsSection.Skills }
        if (skill != null) viewModelScope.launch {
            state.map { it.config.skills }.distinctUntilChanged().collect {
                val details = catching { config.skill(agentId, skill.second, skill.first) }.getOrNull()
                state.update { it.copy(skill = details) }
            }
        }
    }

    fun loadModels(refresh: Boolean = false) = attempt(clearErrors = false) {
        val models = config.models(refresh)
        state.update { it.copy(models = models) }
    }

    fun saveAgent(params: UpdateAgentParams) = attempt {
        config.updateAgent(params)
        state.update { it.copy(saved = true) }
    }

    fun testExec(params: TestExecParams) = attempt {
        state.update { it.copy(testing = true, execTest = null) }
        try {
            val result = config.testExec(params)
            state.update { it.copy(execTest = result) }
        } finally {
            if (config.connection.isCurrent()) state.update { it.copy(testing = false) }
        }
    }

    fun saveImageModel(model: ProviderModelRef?) = attempt {
        require(model == null || model in state.value.imageModels) { "Choose a model that generates images" }
        val saved = config.saveImageModel(model)
        state.update { it.copy(imageModel = saved, saved = true) }
    }

    fun saveServerRules(rules: TrustRules) = attempt {
        val saved = config.saveServerRules(rules)
        state.update { it.copy(serverRules = saved, saved = true) }
    }

    /** Lets [agent] use the shared MCP server [name] or not; [everyAgent] is every Agent, so all of them is stored as null. */
    fun setMcpAccess(name: String, agent: AgentId, on: Boolean, everyAgent: List<AgentId>) = attempt {
        val server = state.value.config.mcp?.firstOrNull { it.scope == ConfigScope.Shared && it.name == name } ?: return@attempt
        val using = (server.agents ?: everyAgent).let { if (on) it + agent else it - agent }.distinct()
        config.saveMcp(SaveMcpParams(agentId, server.copy(agents = using.takeIf { it.toSet() != everyAgent.toSet() })))
    }

    /** Turns [tool] on or off for [agent]; does nothing until that Agent's settings have loaded. */
    fun setToolAccess(agent: AgentId, tool: String, on: Boolean) = attempt {
        val tools = state.value.configs[agent]?.details?.settings?.tools ?: return@attempt
        config.updateAgent(UpdateAgentParams(agent, tools = if (on) (tools + tool).distinct() else tools - tool))
    }

    fun createAgent(params: CreateAgentParams, onCreated: (String) -> Unit) = attempt { onCreated(config.createAgent(params).id.value) }

    fun reloadRoutines() = routinesRepo.load(agentId)

    fun setEnabled(routineId: String, enabled: Boolean) = attempt { routinesRepo.update(agentId, routineId, RoutineSpec(enabled = enabled)) }

    fun setApprovals(routineId: String, approvals: RoutineApprovals) = attempt { routinesRepo.update(agentId, routineId, RoutineSpec(approvals = approvals)) }

    /** Creates a Routine when [routineId] is null. */
    fun saveRoutine(routineId: String?, spec: RoutineSpec, onSaved: (String) -> Unit) = attempt {
        onSaved((if (routineId == null) routinesRepo.create(agentId, spec) else routinesRepo.update(agentId, routineId, spec)).id)
    }

    fun runNow(routineId: String) = attempt { routinesRepo.run(agentId, routineId) }

    fun remove(routineId: String, onRemoved: () -> Unit) = attempt {
        routinesRepo.remove(agentId, routineId)
        onRemoved()
    }

    fun saveSkill(scope: ConfigScope, name: String, content: String, onSaved: (String) -> Unit) = attempt {
        val saved = config.saveSkill(SaveSkillParams(agentId, name, content, scope))
        onSaved(itemKey(saved.scope, saved.name))
    }

    fun deleteSkill(scope: ConfigScope, name: String, onDeleted: () -> Unit) = attempt {
        config.deleteSkill(SkillParams(agentId, name, scope))
        onDeleted()
    }

    fun saveMcp(server: McpServerInfo, onSaved: (String) -> Unit) = attempt {
        val saved = config.saveMcp(SaveMcpParams(agentId, server))
        onSaved(itemKey(saved.scope, saved.name))
    }

    fun removeMcp(scope: ConfigScope, name: String, onRemoved: () -> Unit) = attempt {
        config.removeMcp(McpParams(agentId, name, scope))
        onRemoved()
    }

    fun testMcp(scope: ConfigScope, name: String) = attempt {
        state.update { it.copy(testing = true, mcpTest = null) }
        try {
            val result = config.testMcp(McpParams(agentId, name, scope))
            state.update { it.copy(mcpTest = result) }
        } finally {
            if (config.connection.isCurrent()) state.update { it.copy(testing = false) }
        }
    }

    /** Opens the server's sign-in page; a browser that can't come back (e.g. the port is busy) leaves pasting its URL. */
    fun signInMcp(scope: ConfigScope, name: String) {
        signInJob?.cancel()
        signInJob = attempt {
            val login = config.loginMcp(McpLoginParams(agentId, name, scope, browser.redirect))
            state.update { it.copy(signInUrl = login.url, mcpTest = null) }
            val returned = browser.signIn(login.url)
            state.update { it.copy(signInUrl = null) }
            returned?.let { config.completeMcpLogin(agentId, it) }
        }
    }

    /** Finishes a sign-in with the URL the browser ended on. */
    fun completeMcpSignIn(callbackUrl: String) {
        signInJob?.cancel()
        attempt {
            config.completeMcpLogin(agentId, callbackUrl)
            state.update { it.copy(signInUrl = null) }
        }
    }

    fun cancelMcpSignIn() {
        signInJob?.cancel()
        state.update { it.copy(signInUrl = null) }
    }

    fun signOutMcp(scope: ConfigScope, name: String) = attempt { config.logoutMcp(McpParams(agentId, name, scope)) }

    /** Loads the open server-wide section's settings, e.g. to retry after a failure. */
    fun reloadServer() {
        when (state.value.route.section) {
            SettingsSection.Providers, SettingsSection.Images -> attempt { config.imageModel().let { m -> state.update { it.copy(imageModel = m) } } }
            SettingsSection.Tasks -> attempt { config.tasksSetup().also { s -> state.update { it.copy(tasks = s) }; loadLists(TaskProviderRef(s.settings.provider)) } }
            SettingsSection.Knowledge -> attempt { config.knowledgeSetup().let { s -> state.update { it.copy(knowledge = s) } } }
            SettingsSection.Secrets -> loadSecrets()
            SettingsSection.Search -> loadService(ServiceKind.Search)
            SettingsSection.Notifications -> loadService(ServiceKind.Notifications)
            SettingsSection.Harnesses -> config.connection.harnesses.load()
            SettingsSection.Hub -> attempt {
                config.agents().forEach { config.load(it.id) }
                config.serverRules().let { r -> state.update { it.copy(serverRules = r) } }
            }
            else -> Unit
        }
    }

    /** Loads a provider's lists: the saved settings' once, e.g. when it's picked in the Tasks section, or draft ones' each time. */
    fun loadLists(ref: TaskProviderRef) {
        listsJob?.cancel()
        if (ref.options == null && ref.provider in state.value.providerLists) return
        listsJob = attempt {
            state.update { it.copy(testing = true) }
            try {
                val lists = config.providerLists(ref)
                state.update { it.copy(providerLists = it.providerLists + (ref.provider to lists), errors = emptyList()) }
            } finally {
                // A newer load may have replaced this one; it clears the flag when it ends.
                if (config.connection.isCurrent() && currentCoroutineContext().job === listsJob) state.update { it.copy(testing = false) }
            }
        }
    }

    fun authorizeTasks(provider: String) {
        listsJob?.cancel()
        listsJob = attempt {
            state.update { it.copy(testing = true) }
            try {
                val lists = config.authorizeTasks(provider)
                state.update { it.copy(providerLists = it.providerLists + (provider to lists), errors = emptyList()) }
            } finally {
                if (config.connection.isCurrent()) state.update { it.copy(testing = false) }
            }
        }
    }

    fun saveTasks(params: SaveTasksParams) = attempt {
        val saved = config.saveTasks(params)
        state.update { it.copy(tasks = saved, saved = true) }
    }

    fun saveKnowledge(settings: KnowledgeSettings) = attempt {
        val saved = config.saveKnowledge(settings)
        state.update { it.copy(knowledge = saved, saved = true) }
    }

    fun testKnowledge(settings: KnowledgeSettings) = attempt {
        state.update { it.copy(testing = true, knowledgeTest = null) }
        try {
            val result = config.testKnowledge(settings)
            state.update { it.copy(knowledgeTest = result) }
        } finally {
            if (config.connection.isCurrent()) state.update { it.copy(testing = false) }
        }
    }

    fun editAcp(change: (AcpForm) -> AcpForm) = state.update { s -> s.copy(acp = s.acp?.let(change), saved = false) }

    /** Checks the ACP command as typed, on the Server's machine. */
    fun checkAcp() = attempt {
        val form = state.value.acp ?: return@attempt
        val connections = state.value.harnesses.connections.orEmpty()
        editAcp { it.copy(checking = true) }
        try {
            val probe = config.connection.harnesses.probe(form.connection(connections))
            editAcp { it.copy(probe = probe, probed = form.acp, name = it.name.ifBlank { probe.title.orEmpty() }) }
        } finally {
            if (config.connection.isCurrent()) editAcp { it.copy(checking = false) }
        }
    }

    /** Saves the ACP command, then checks it so every Device sees its readiness. */
    fun saveAcp(onSaved: (String) -> Unit) = attempt {
        val form = state.value.acp ?: return@attempt
        val connection = form.connection(state.value.harnesses.connections.orEmpty())
        val harnesses = config.connection.harnesses
        harnesses.save(connection)
        catching { harnesses.probe(connection) }
        state.update { it.copy(saved = true, acp = null) }
        onSaved(connection.id)
    }

    fun editNative(change: (NativeForm) -> NativeForm) = state.update { s -> s.copy(native = s.native?.let(change), saved = false) }

    /** Checks the Claude Code or Codex CLI as typed, on the Server's machine, without a prompt. */
    fun checkNative() = attempt {
        val form = state.value.native ?: return@attempt
        editNative { it.copy(checking = true) }
        try {
            val probe = config.connection.harnesses.probe(form.connection(state.value.harnesses.connections.orEmpty()))
            editNative { it.copy(probe = probe, probed = form.target) }
        } finally {
            if (config.connection.isCurrent()) editNative { it.copy(checking = false) }
        }
    }

    fun saveNative(onSaved: (String) -> Unit) = attempt {
        val form = state.value.native ?: return@attempt
        val connection = form.connection(state.value.harnesses.connections.orEmpty())
        val harnesses = config.connection.harnesses
        harnesses.save(connection)
        catching { harnesses.probe(connection) }
        state.update { it.copy(saved = true, native = null) }
        onSaved(connection.id)
    }

    fun editLink(change: (LinkForm) -> LinkForm) = state.update { it.copy(link = change(it.link)) }

    /** Links the Server in the link form, then opens it to pick its Agents with [onLinked]. */
    fun link(onLinked: (String) -> Unit) = attempt {
        val form = state.value.link
        val connection = form.connection(state.value.harnesses.connections.orEmpty())
        editLink { it.copy(linking = true) }
        try {
            val harnesses = config.connection.harnesses
            form.invite?.let { harnesses.join(connection, it) } ?: harnesses.link(connection, requireNotNull(form.address), form.token.trim())
            state.update { it.copy(link = LinkForm(), saved = true) }
            onLinked(connection.id)
        } finally {
            if (config.connection.isCurrent()) editLink { it.copy(linking = false) }
        }
    }

    fun editShare(change: (ShareForm) -> ShareForm) = state.update { it.copy(share = change(it.share)) }

    /** Makes a link code for the picked Agents; making it again replaces the last one, which stops working. */
    fun share() = attempt {
        val form = state.value.share
        val id = form.id ?: uniqueId(form.name, state.value.grants.orEmpty().map { it.id }, "share")
        val token = config.connection.harnesses.share(id, form.agents)
        editShare { it.copy(id = id, token = token, invite = null) }
        loadGrants()
    }

    /** Makes a private-tunnel invite for the link code [id], shown in the share form; it fails while Tailcat sharing is off. */
    fun inviteShare(id: String) = attempt {
        val own = state.value.share.id == id
        val grant = state.value.grants?.firstOrNull { it.id == id }
        if (!own) editShare { ShareForm(name = id, agents = grant?.agentIds.orEmpty(), id = id) }
        editShare { it.copy(inviting = true) }
        try {
            val invite = config.connection.harnesses.invite(id)
            editShare { if (it.id == id) it.copy(invite = invite) else it }
        } finally { editShare { it.copy(inviting = false) } }
    }

    fun loadGrants() = attempt { config.connection.harnesses.grants().let { g -> state.update { it.copy(grants = g) } } }

    /** Stops the link code [id] working; the Server using it can no longer run those Agents. */
    fun revokeShare(id: String) = attempt {
        config.connection.harnesses.revoke(id)
        state.update { s -> s.copy(share = if (s.share.id == id) ShareForm() else s.share, grants = s.grants?.filterNot { it.id == id }) }
        loadGrants()
    }

    fun checkHarness(id: String) = attempt { config.connection.harnesses.check(id) }

    fun removeHarness(id: String, onRemoved: () -> Unit) = attempt {
        config.connection.harnesses.delete(id)
        onRemoved()
    }

    private fun loadService(kind: ServiceKind) = attempt { config.service(kind).let { s -> state.update { it.copy(services = it.services + (kind to s)) } } }

    fun saveService(params: SaveServiceParams) = attempt {
        val saved = config.saveService(params)
        state.update { it.copy(services = it.services + (params.kind to saved), saved = true) }
    }

    /** Allows what [access]'s installation requests, then reloads [kind] so its form can test and save. */
    fun approveService(kind: ServiceKind, access: ServiceAccess) = attempt {
        config.approvePlugin(ApprovePluginParams(access.instance, access.requested))
        config.service(kind).let { s -> state.update { it.copy(services = it.services + (kind to s)) } }
    }

    fun testService(params: TestServiceParams) = attempt {
        state.update { it.copy(testing = true, serviceTest = null) }
        try {
            val result = config.testService(params)
            state.update { it.copy(serviceTest = result) }
        } finally {
            if (config.connection.isCurrent()) state.update { it.copy(testing = false) }
        }
    }

    private val chatGptSignIn = ProviderSignIn(config, browser, viewModelScope,
        changed = { value -> state.update { it.copy(providerSignIn = value) } })
    fun signInWithChatGPT(anotherAccount: Boolean = false, requestConsent: Boolean = false) = chatGptSignIn.start("codex", anotherAccount, requestConsent)
    fun completeChatGPTSignIn(callbackUrl: String) = chatGptSignIn.complete(callbackUrl)
    fun cancelChatGPTSignIn() = chatGptSignIn.cancel()

    fun loginProvider(id: String) = attempt {
        chatGptSignIn.cancel()
        state.update { it.copy(deviceCode = null) }
        val code = config.loginProvider(id)
        state.update { it.copy(deviceCode = id to code) }
    }

    fun saveProviderApiKey(id: String, value: String) = attempt {
        config.saveProviderApiKey(id, value)
        state.update { it.copy(saved = true) }
    }

    fun logoutProvider(id: String) = attempt { config.logoutProvider(id) }

    fun downloadModel(provider: String, model: String) = attempt { config.downloadModel(provider, model) }
    fun cancelModelDownload(provider: String) = attempt { config.cancelModelDownload(provider) }
    fun removeModel(provider: String, model: String) = attempt { config.removeModel(provider, model) }

    fun loadSecrets() = attempt { config.secretProviders().let { s -> state.update { it.copy(secrets = s) } } }

    fun connectSecrets(scheme: String, token: String) = attempt {
        state.update { it.copy(testing = true) }
        try {
            secretStatus(config.connectSecrets(scheme, token))
            state.update { it.copy(saved = true, secretEntries = emptyMap()) }
        } finally {
            if (config.connection.isCurrent()) state.update { it.copy(testing = false) }
        }
    }

    fun disconnectSecrets(scheme: String) = attempt {
        secretStatus(config.disconnectSecrets(scheme))
        state.update { it.copy(secretEntries = emptyMap()) }
    }

    fun refreshSecrets() = attempt {
        config.refreshSecrets()
        state.update { it.copy(saved = true, secretEntries = emptyMap()) }
    }

    /** Loads the names under [path] (scheme first) unless they're loaded. */
    fun browseSecrets(path: List<String>) {
        if (path in state.value.secretEntries) return
        attempt { config.browseSecrets(path.first(), path.drop(1)).let { e -> state.update { it.copy(secretEntries = it.secretEntries + (path to e)) } } }
    }

    private fun secretStatus(status: SecretProviderStatus) =
        state.update { s -> s.copy(secrets = s.secrets.orEmpty().filter { it.scheme != status.scheme } + status) }

    private fun attempt(clearErrors: Boolean = true, block: suspend () -> Unit): Job {
        state.update { it.copy(errors = if (clearErrors) emptyList() else it.errors, saved = false) }
        return viewModelScope.launch {
            try {
                config.connection.run { block() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: DisconnectedException) {
            } catch (e: Exception) {
                state.update { it.copy(errors = it.errors + (e.userMessage)) }
            }
        }
    }
}
