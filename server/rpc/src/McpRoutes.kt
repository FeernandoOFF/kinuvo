package kinuvo.server.rpc

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.mcp.McpError
import kinuvo.protocol.mcp.McpOperations
import kinuvo.server.Call
import kinuvo.server.plugin.McpAgentNotFound
import kinuvo.server.plugin.McpConflict
import kinuvo.server.plugin.McpInvalid
import kinuvo.server.plugin.McpNotInstalled
import kinuvo.server.plugin.McpServerNotFound
import kinuvo.server.plugin.McpSignInFailed
import kinuvo.server.plugin.McpSignInRequired
import kotlinx.coroutines.CancellationException

internal fun RouteBuilder.mcpRoutes() = with(McpOperations) {
    bind(List) { declared { server.mcp.mcpServers(agent(it.agentId)) } }
    bind(Save) { declared { server.mcp.saveMcp(it) } }
    bind(Remove) { declared { server.mcp.removeMcp(it) } }
    bind(Test) { declared { server.mcp.testMcp(it) } }
    bind(Login) { declared { server.mcp.loginMcp(it) } }
    bind(LoginComplete) { declared { server.mcp.completeMcpLogin(it) } }
    bind(Logout) { declared { server.mcp.logoutMcp(it) } }
    bind(AppResource) { declared { server.appResource(it) } }
    bind(AppCallTool) { declared { server.appCallTool(agent(it.app.agentId), it) } }
}

context(_: Raise<McpError>)
internal suspend fun Call.agent(id: AgentId) = server.admin.findAgent(id) ?: raise(McpError.NoAgent(id))

/** MCP plugins refuse with typed exceptions, which a contract that can only throw can't declare. Anything else stays `internal`. */
context(_: Raise<McpError>)
internal inline fun <T> declared(block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: McpAgentNotFound) {
    raise(McpError.NoAgent(e.id))
} catch (e: McpServerNotFound) {
    raise(McpError.NoServer(e.name, e.scope))
} catch (e: McpInvalid) {
    raise(McpError.Invalid(e.message ?: e.toString()))
} catch (e: McpSignInFailed) {
    raise(McpError.SignInFailed(e.message ?: e.toString()))
} catch (e: McpSignInRequired) {
    raise(McpError.SignInFailed(e.message ?: e.toString()))
} catch (e: McpConflict) {
    raise(McpError.Conflict(e.message ?: e.toString()))
} catch (e: McpNotInstalled) {
    raise(McpError.NotInstalled)
}
