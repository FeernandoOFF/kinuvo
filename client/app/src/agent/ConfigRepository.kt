package kinuvo.app.agent

import kinuvo.protocol.provider.ProviderOperations
import kinuvo.app.connection.*
import kinuvo.client.ConnectionState
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.board.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.mcp.*
import kinuvo.protocol.model.*
import kinuvo.protocol.secret.*
import kinuvo.protocol.service.*
import kinuvo.protocol.plugin.ApprovePluginParams
import kinuvo.protocol.plugin.PluginOperations
import kinuvo.protocol.skill.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** One Agent's settings, Skills and MCP servers; null until loaded. */
data class AgentConfig(val details: AgentDetails? = null, val skills: List<SkillInfo>? = null, val mcp: List<McpServerInfo>? = null)

/** The connected Server's [AgentConfig]s, reloaded after every change made here. */
class ConfigRepository(internal val connection: ConnectedServer) : ServerBound {
    /** By Agent ID. */
    val state: StateFlow<Map<AgentId, AgentConfig>>
        field = MutableStateFlow(emptyMap())

    /** Whether a Server is connected now; screens load what they need when it turns true. */
    val connected: StateFlow<Boolean>
        field = MutableStateFlow(false)

    /** The Server's model providers and their sign-in, null until loaded. */
    val providers: StateFlow<List<ProviderInfo>?>
        field = MutableStateFlow(null)

    private val scope get() = connection.scope
    private val client get() = connection.client
    private var attached: Job? = null
    private val revisions = mutableMapOf<AgentId, Long>()
    private val detailOpenings = mutableMapOf<AgentId, String?>()

    override fun attach(client: KinuvoClient) {
        clear()
        var initial = true
        attached = scope.launch {
            launch { client.events(ProviderOperations.ProvidersChanged).collect { providers.value = offered(it) } }
            launch { client.state.collect { connected.value = it is ConnectionState.Connected } }
            client.refreshes {
                val opening = client.streamOpenings?.value?.opened?.stream
                state.value.keys.filter { agent ->
                    if (client.streamOpenings == null) !initial
                    else agent !in detailOpenings || detailOpenings[agent] != opening
                }.forEach(::load)
                initial = false
                catching { client.call(ProviderOperations.List, Unit) }.onSuccess { providers.value = offered(it) }
            }
        }
    }

    override fun detach() { clear() }

    /** Also reloads [agentId] after every reconnect, even if this first load fails. */
    fun load(agentId: AgentId) = scope.launch {
        detailOpenings[agentId] = client?.streamOpenings?.value?.opened?.stream
        edit(agentId) { it }
        val details = loadDetails(agentId)
        details.join()
        if (details.isCancelled) return@launch
        loadSkills(agentId)
        loadMcp(agentId)
    }

    fun loadDetails(agentId: AgentId) = scope.launch {
        edit(agentId) { it }
        detailOpenings[agentId] = client?.streamOpenings?.value?.opened?.stream
        val revision = revise(agentId)
        catching { call { it.call(AgentOperations.Get, AgentRef(agentId)) } }.onSuccess { details ->
            if (revisions[agentId] == revision) edit(agentId) { it.copy(details = details) }
        }
    }

    suspend fun details(agentId: AgentId) = call { it.call(AgentOperations.Get, AgentRef(agentId)) }

    private fun offered(providers: List<ProviderInfo>) = providers.filter { connection.offers(it.id) }

    suspend fun discoverEndpoint(params: CustomEndpointParams) = call { it.call(ProviderOperations.DiscoverEndpoint, params) }
    suspend fun saveEndpoint(params: CustomEndpointParams) = call { it.call(ProviderOperations.SaveEndpoint, params) }

    suspend fun providerAccounts() = offered(call { it.call(ProviderOperations.List, Unit) })

    suspend fun models(refresh: Boolean = false) = call { it.call(ProviderOperations.Models, ModelsParams(refresh)) }.let { catalog ->
        catalog.copy(providers = catalog.providers.filter { connection.offers(it.id) })
    }

    suspend fun createAgent(params: CreateAgentParams) = call { it.call(AgentOperations.Create, params) }

    suspend fun updateAgent(params: UpdateAgentParams) = connection.run {
        val details = call { it.call(AgentOperations.Update, params) }
        revise(params.agentId)
        edit(params.agentId) { it.copy(details = details) }
    }

    suspend fun testExec(params: TestExecParams) = call { it.call(AgentOperations.TestExec, params) }

    suspend fun agents() = call { it.call(AgentOperations.List, Unit) }
    suspend fun imageModel() = call { it.call(ProviderOperations.ImageModel, Unit) }
    suspend fun saveImageModel(model: ProviderModelRef?) = call { it.call(ProviderOperations.SaveImageModel, model) }
    suspend fun serverRules() = call { it.call(AgentOperations.ServerRules, Unit) }
    suspend fun saveServerRules(rules: TrustRules) = call { it.call(AgentOperations.SaveServerRules, rules) }

    suspend fun deleteAgent(agentId: AgentId) = connection.run {
        call { it.call(AgentOperations.Delete, AgentRef(agentId)) }
        state.update { it - agentId }
    }

    suspend fun skill(agentId: AgentId, name: String, scope: ConfigScope?) = call { it.call(SkillOperations.Get, SkillParams(agentId, name, scope)) }

    suspend fun saveSkill(params: SaveSkillParams): SkillInfo = connection.run { call { it.call(SkillOperations.Save, params) }.also { loadSkills(params.agentId) } }

    suspend fun deleteSkill(params: SkillParams) = connection.run {
        call { it.call(SkillOperations.Delete, params) }
        loadSkills(params.agentId)
    }

    suspend fun saveMcp(params: SaveMcpParams): McpServerInfo = connection.run { call { it.call(McpOperations.Save, params) }.also { loadMcp(params.agentId) } }

    suspend fun removeMcp(params: McpParams) = connection.run {
        call { it.call(McpOperations.Remove, params) }
        loadMcp(params.agentId)
    }

    suspend fun testMcp(params: McpParams) = connection.run { call { it.call(McpOperations.Test, params) }.also { if (it.needsLogin) loadMcp(params.agentId) } }

    suspend fun loginMcp(params: McpLoginParams) = call { it.call(McpOperations.Login, params) }

    suspend fun completeMcpLogin(agentId: AgentId, callbackUrl: String) = connection.run {
        call { it.call(McpOperations.LoginComplete, McpLoginCompleteParams(callbackUrl)) }
        loadMcp(agentId)
    }

    suspend fun logoutMcp(params: McpParams) = connection.run {
        call { it.call(McpOperations.Logout, params) }
        loadMcp(params.agentId)
    }

    suspend fun tasksSetup() = call { it.call(TaskOperations.Settings, Unit) }

    suspend fun saveTasks(params: SaveTasksParams) = call { it.call(TaskOperations.SaveSettings, params) }

    suspend fun providerLists(ref: TaskProviderRef) = call { it.call(TaskOperations.ProviderLists, ref) }
    suspend fun authorizeTasks(provider: String) = call { it.call(TaskOperations.Authorize, TaskProviderRef(provider)) }

    suspend fun knowledgeSetup() = call { it.call(KnowledgeOperations.Settings, Unit) }

    suspend fun saveKnowledge(settings: KnowledgeSettings) = call { it.call(KnowledgeOperations.SaveSettings, settings) }
    suspend fun testKnowledge(settings: KnowledgeSettings) = call { it.call(KnowledgeOperations.Test, settings) }

    suspend fun service(kind: ServiceKind) = call { it.call(ServiceOperations.Settings, ServiceRef(kind)) }
    suspend fun saveService(params: SaveServiceParams) = call { it.call(ServiceOperations.Save, params) }
    suspend fun testService(params: TestServiceParams) = call { it.call(ServiceOperations.Test, params) }
    suspend fun approvePlugin(params: ApprovePluginParams) = call { it.call(PluginOperations.Approve, params) }

    suspend fun signInProvider(id: String, redirectUri: String, anotherAccount: Boolean = false, requestConsent: Boolean = false) = call { it.call(ProviderOperations.SignIn, ProviderSignInParams(id, redirectUri, anotherAccount, requestConsent)) }
    suspend fun cancelProviderSignIn(id: String) = call { it.call(ProviderOperations.SignInCancel, ProviderRef(id)) }
    suspend fun completeProviderSignIn(id: String, callbackUrl: String) = call { it.call(ProviderOperations.SignInComplete, ProviderSignInCompleteParams(id, callbackUrl)) }

    suspend fun loginProvider(id: String) = call { it.call(ProviderOperations.Login, ProviderRef(id)) }
    suspend fun saveProviderApiKey(id: String, value: String) = call { it.call(ProviderOperations.ApiKey, SetProviderApiKeyParams(id, value)) }
    suspend fun logoutProvider(id: String) = call { it.call(ProviderOperations.Logout, ProviderRef(id)) }
    suspend fun downloadModel(provider: String, model: String) = call { it.call(ProviderOperations.Download, ProviderModelRef(provider, model)) }
    suspend fun cancelModelDownload(provider: String) = call { it.call(ProviderOperations.CancelDownload, ProviderRef(provider)) }
    suspend fun removeModel(provider: String, model: String) = call { it.call(ProviderOperations.RemoveModel, ProviderModelRef(provider, model)) }

    suspend fun secretProviders() = call { it.call(SecretOperations.Status, Unit) }
    suspend fun connectSecrets(scheme: String, token: String) = call { it.call(SecretOperations.Connect, ConnectSecretsParams(scheme, token)) }
    suspend fun disconnectSecrets(scheme: String) = call { it.call(SecretOperations.Disconnect, SecretProviderRef(scheme)) }
    suspend fun browseSecrets(scheme: String, path: List<String>) = call { it.call(SecretOperations.Browse, BrowseSecretsParams(scheme, path)) }
    suspend fun refreshSecrets() = call { it.call(SecretOperations.Refresh, Unit) }

    private suspend fun loadSkills(agentId: AgentId) {
        catching { call { it.call(SkillOperations.List, AgentRef(agentId)) } }.onSuccess { s -> edit(agentId) { it.copy(skills = s) } }
    }

    suspend fun mcpServers(agentId: AgentId) = call { it.call(McpOperations.List, AgentRef(agentId)) }

    private suspend fun loadMcp(agentId: AgentId) {
        catching { call { it.call(McpOperations.List, AgentRef(agentId)) } }.onSuccess { m -> edit(agentId) { it.copy(mcp = m) } }
    }

    private fun revise(agentId: AgentId): Long = ((revisions[agentId] ?: 0) + 1).also { revisions[agentId] = it }

    private fun edit(agentId: AgentId, change: (AgentConfig) -> AgentConfig) = state.update { it + (agentId to change(it[agentId] ?: AgentConfig())) }

    private suspend fun <T> call(block: suspend (KinuvoClient) -> T): T =
        connection.call(block)

    private fun clear() {
        connected.value = false
        attached?.cancel()
        state.value = emptyMap()
        revisions.clear()
        detailOpenings.clear()
        providers.value = null
    }
}
