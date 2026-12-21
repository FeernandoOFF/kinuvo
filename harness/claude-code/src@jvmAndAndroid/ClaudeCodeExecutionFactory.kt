package kinuvo.harness.claudecode

import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionSession
import kinuvo.harness.HarnessGates
import kinuvo.harness.SessionBinding
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.HarnessConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Not wired into any catalog, host or preset: its gates stay unproven, so the Server refuses ordinary admission, and [requests] is a fixed
 * refusal until a policy gate replaces it. There is no Claude Code connection variant yet; [launchOptions] and [launcher] stand in for one.
 */
class ClaudeCodeExecutionFactory(
    private val io: CoroutineDispatcher,
    private val launchOptions: ClaudeCodeLaunchOptions = ClaudeCodeLaunchOptions(),
    private val launcher: ClaudeCodeLauncher = processLauncher(io),
    private val requests: ClaudeCodeRequestHandler = DenyClaudeCodeRequests,
    private val stopTimeoutMillis: Long = 3_000,
) : ExecutionFactory {
    init {
        require(launchOptions.permissionMode == ClaudeCodePermissionMode.Default) { "Claude Code runs in default permission mode" }
        require(launchOptions.resume == null) { "Resume comes from the binding" }
    }

    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates.Unproven

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
        require(registration.connectionId == config.id) { "Agent ${registration.id.value} is not bound to connection ${config.id}" }
        require(config.host == null) { "Claude Code runs on the Server's own host" }
        val cwd = requireNotNull(registration.cwd) { "Claude Code needs a working directory" }
        require(File(cwd).isAbsolute) { "The working directory must be absolute: $cwd" }
        val previous = binding.state.snapshot().externalSessionId
        val own = binding.scope + SupervisorJob(binding.scope.coroutineContext[Job])
        var connection: ClaudeCodeConnection? = null
        try {
            val argv = launchOptions.copy(resume = previous, includePartialMessages = true, tools = emptyList(), settingSources = emptyList()).argv()
            val process = ClaudeCodeProcess.start(argv, own, io, cwd, launcher = launcher)
            connection = ClaudeCodeConnection(process, requests, own).also { it.initialize(PolicyHooks) }
            return ClaudeCodeSession(connection, binding, own, previous, stopTimeoutMillis).also { it.start() }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                connection?.close()
                own.cancel()
            }
            throw e
        }
    }
}
