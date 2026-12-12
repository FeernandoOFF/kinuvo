package kinuvo.plugins.mcp

import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.McpAgentNotFound
import kinuvo.server.plugin.McpInvalid
import kinuvo.server.plugin.McpServerNotFound
import kinuvo.server.plugin.McpSignInFailed
import kinuvo.server.plugin.requireNewServer
import kinuvo.server.plugin.McpManagement
import kinuvo.server.plugin.SecretResolver
import kinuvo.server.plugin.PluginStorage
import kinuvo.protocol.agent.*
import kinuvo.protocol.mcp.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** MCP servers from the Agents' `mcp.json` files, signing in through the [McpPlugin]'s [auth]. */
internal class McpServersManagement(private val files: PluginStorage, private val secrets: SecretResolver, private val auth: McpAuth, private val now: () -> Long) : McpManagement {
    private val lock = Mutex()
    private fun agent(id: AgentId) = Agent(id, id.value, AgentConfig()).also { if (!files.agentExists(id)) throw McpAgentNotFound(id) }
    override suspend fun removeAgent(id: AgentId) {
        auth.signIns.removeAll(McpPlugin.signInScope(id, ConfigScope.Agent))
        lock.withLock {
            val shared = McpFiles(files.sharedMcp, ConfigScope.Shared)
            shared.list().filter { id in it.agents.orEmpty() }.forEach { shared.save(it.copy(agents = it.agents!! - id)) }
        }
    }
    override fun onSignInNeeded(listener: suspend (agentId: AgentId, server: String) -> Unit) { auth.onSignInNeeded = listener }
    override suspend fun mcpServers(agent: Agent): List<McpServerInfo> {
        val own = mcpFiles(agent, ConfigScope.Agent).list()
        val all = own + mcpFiles(agent, ConfigScope.Shared).list().map { s -> s.copy(active = own.none { it.name == s.name }) }
        return all.map { s -> if (s.url == null) s else s.copy(auth = auth.status(signInId(agent, s))) }
    }

    override suspend fun saveMcp(p: SaveMcpParams, createOnly: Boolean): McpServerInfo = lock.withLock {
        try {
            require(p.server.command == null || stdioSupported) { "Local (stdio) MCP servers need a desktop Server; use an HTTP one" }
            val agent = agent(p.agentId)
            if (createOnly) mcpServers(agent).requireNewServer(p)
            mcpFiles(agent, p.server.scope).save(p.server)
        } catch (e: IllegalArgumentException) {
            throw McpInvalid(e.message ?: e.toString())
        }
    }

    override suspend fun removeMcp(p: McpParams) = lock.withLock {
        val agent = agent(p.agentId)
        val scope = p.scope ?: mcpServer(agent, p.name, null).scope
        if (!mcpFiles(agent, scope).remove(p.name)) throw McpServerNotFound(p.name, scope)
        auth.logout("${McpPlugin.signInScope(agent.id, scope)}/${p.name}")
        Unit
    }

    override suspend fun testMcp(p: McpParams): McpTestResult {
        val agent = agent(p.agentId)
        val server = mcpServer(agent, p.name, p.scope)
        val result = testMcp(server, { secrets.expand(it, files.loadEnv(agent.id), "Kinuvo: testing MCP server ${p.name} (Agent ${agent.id})") },
            now, auth, McpPlugin.signInScope(agent.id, server.scope))
        return result.copy(error = result.error?.let { secrets.redact(it) })
    }

    override suspend fun loginMcp(p: McpLoginParams): McpLogin {
        val agent = agent(p.agentId)
        val server = mcpServer(agent, p.name, p.scope)
        val url = signingIn {
            loginMcp(server, auth, McpPlugin.signInScope(agent.id, server.scope), p.redirect, McpParams(agent.id, server.name, server.scope)) {
                secrets.expand(it, files.loadEnv(agent.id), "Kinuvo: signing in to MCP server ${p.name} (Agent ${agent.id})")
            }
        }
        return McpLogin(url)
    }

    override suspend fun completeMcpLogin(p: McpLoginCompleteParams): McpServerInfo {
        val owner = signingIn { auth.complete(p.callbackUrl) }
        val agent = agent(owner.agentId)
        return mcpServers(agent).first { it.name == owner.name && it.scope == owner.scope }
    }

    override suspend fun logoutMcp(p: McpParams) {
        val agent = agent(p.agentId)
        auth.logout(signInId(agent, mcpServer(agent, p.name, p.scope)))
    }

    private fun signInId(agent: Agent, server: McpServerInfo) = "${McpPlugin.signInScope(agent.id, server.scope)}/${server.name}"

    private suspend fun mcpServer(agent: Agent, name: String, scope: ConfigScope?) =
        mcpServers(agent).firstOrNull { it.name == name && (if (scope == null) it.active else it.scope == scope) } ?: throw McpServerNotFound(name)

    private fun mcpFiles(agent: Agent, scope: ConfigScope) = when (scope) {
        ConfigScope.Agent -> McpFiles(files.mcp(agent.id), scope)
        ConfigScope.Shared -> McpFiles(files.sharedMcp, scope)
        ConfigScope.External -> throw McpInvalid("MCP servers are either the Agent's or shared")
    }

    private inline fun <T> signingIn(block: () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: McpInvalid) {
        throw e
    } catch (e: Exception) {
        throw McpSignInFailed(e.message ?: e.toString())
    }

}
