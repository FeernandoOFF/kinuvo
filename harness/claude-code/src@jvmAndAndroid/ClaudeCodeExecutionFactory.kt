package kinuvo.harness.claudecode

import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionSession
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessToolCategory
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
 * Not wired into any catalog, host or preset. Every tool call is decided by
 * [policy]; the launch restricts the CLI's tools, settings and MCP servers. There is no Claude Code connection variant yet; [launchOptions] and [launcher] stand in for one.
 */
class ClaudeCodeExecutionFactory(
    private val io: CoroutineDispatcher,
    private val policy: HarnessPolicy,
    private val launchOptions: ClaudeCodeLaunchOptions = ClaudeCodeLaunchOptions(),
    private val launcher: ClaudeCodeLauncher = processLauncher(io),
    private val stopTimeoutMillis: Long = 3_000,
) : ExecutionFactory {
    init {
        require(launchOptions.resume == null) { "Resume comes from the binding" }
    }

    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(
        HarnessToolCategory.entries.associateWith { if (it == HarnessToolCategory.Other) HarnessGate.Disabled else HarnessGate.Policy },
        toolIdentity = true,
    )

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
        require(registration.connectionId == config.id) { "Agent ${registration.id.value} is not bound to connection ${config.id}" }
        require(config.host == null) { "Claude Code runs on the Server's own host" }
        val cwd = requireNotNull(registration.cwd) { "Claude Code needs a working directory" }
        require(File(cwd).isAbsolute) { "The working directory must be absolute: $cwd" }
        val previous = binding.state.snapshot().externalSessionId
        val own = binding.scope + SupervisorJob(binding.scope.coroutineContext[Job])
        val requests = ClaudeCodeRequests(registration, binding, policy)
        var connection: ClaudeCodeConnection? = null
        try {
            val process = ClaudeCodeProcess.start(launchOptions.copy(resume = previous).argv(), own, io, cwd, ClaudeCodeEnvironment, launcher)
            connection = ClaudeCodeConnection(process, requests, own).also {
                it.initialize(PolicyHooks)
                it.verifyHooks()
                it.verifySettings()
            }
            return ClaudeCodeSession(connection, binding, own, previous, stopTimeoutMillis, requests).also { it.start() }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                requests.close()
                connection?.close()
                own.cancel()
            }
            throw e
        }
    }
}
