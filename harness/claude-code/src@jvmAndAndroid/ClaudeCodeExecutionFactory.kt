package kinuvo.harness.claudecode

import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionSession
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.STALL_MILLIS
import kinuvo.harness.SessionBinding
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionProbe
import kinuvo.protocol.execution.ExecutionReadiness
import kinuvo.protocol.execution.HarnessConfigOption
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.HarnessModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.plus
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.nio.file.Files
import java.io.File
import java.io.IOException

/**
 * Serves [ExecutionConnection.ClaudeCode] connections only; the typed connection is read on every call. Every tool call is decided by
 * [policy]; the launch restricts the CLI's tools, settings and MCP servers. [launcher] is the test seam for the process.
 */
class ClaudeCodeExecutionFactory(
    private val io: CoroutineDispatcher,
    private val policy: HarnessPolicy,
    private val launcher: ClaudeCodeLauncher = processLauncher(io),
    private val stopTimeoutMillis: Long = 3_000,
    private val probeTimeoutMillis: Long = 20_000,
    private val stallMillis: Long = STALL_MILLIS,
    private val temporaryDirectory: () -> File = { File(System.getProperty("java.io.tmpdir")) },
) : ExecutionFactory {
    private fun claudeCode(config: HarnessConnection): ExecutionConnection.ClaudeCode? =
        (config.connection as? ExecutionConnection.ClaudeCode)?.takeIf { config.host == null }

    private fun options(connection: ExecutionConnection.ClaudeCode, resume: String? = null) =
        ClaudeCodeLaunchOptions(connection.executable, resume, connection.model)

    override fun gates(config: HarnessConnection, mode: String?): HarnessGates {
        if (claudeCode(config) == null || mode != null) return HarnessGates.Unproven
        return HarnessGates(
            HarnessToolCategory.entries.associateWith { if (it == HarnessToolCategory.Other) HarnessGate.Disabled else HarnessGate.Policy },
            toolIdentity = true,
        )
    }

    override suspend fun discover(config: HarnessConnection, cwd: String): List<HarnessConfigOption>? =
        if (claudeCode(config) == null) null else emptyList()

    /** Checks the executable, version, locked initialize, hooks, settings and sign-in without a model request, in a throwaway working directory. */
    override suspend fun probe(config: HarnessConnection): ExecutionProbe {
        val connection = claudeCode(config) ?: return unready("Not a Claude Code connection on this host", "unsupported")
        val launch = try { options(connection) } catch (e: IllegalArgumentException) { return unready("The Claude Code connection is invalid", "incompatible") }
        val directory = withContext(io) { Files.createTempDirectory(temporaryDirectory().toPath(), "kinuvo-claude-probe").toFile() }
        return try {
            withTimeoutOrNull(probeTimeoutMillis) { check(launch, directory) } ?: unready("Claude Code did not answer in time", "unavailable")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            unready("Claude Code could not be started", "not_found")
        } catch (e: Exception) {
            unready("Claude Code could not be checked", "unavailable")
        } finally {
            withContext(NonCancellable + io) { directory.deleteRecursively() }
        }
    }

    private suspend fun check(launch: ClaudeCodeLaunchOptions, directory: File): ExecutionProbe {
        val cwd = directory.path
        val reported = command(listOf(launch.executable, "--version"), cwd)
        if (reported.exit != 0) return unready("Claude Code did not report its version", "unavailable")
        val version = reported.output.trim().substringBefore(' ').takeIf { it.isNotEmpty() }
        if (version == null || !isSupportedClaudeCodeVersion(version)) return unready("Claude Code ${version?.take(40) ?: "(unknown version)"} is not supported. Use $SUPPORTED_CLAUDE_CODE", "incompatible", version)
        val scope = CoroutineScope(SupervisorJob() + io)
        var process: ClaudeCodeProcess? = null
        val models: List<HarnessModel>
        try {
            process = ClaudeCodeProcess.start(launch.argv(), scope, io, cwd, ClaudeCodeEnvironment, launcher)
            val connection = ClaudeCodeConnection(process, ProbeHandler, scope)
            models = connection.initialize(PolicyHooks).offeredModels()
            connection.verifyHooks()
            connection.verifySettings()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (process == null) throw e
            return when (e) {
                is IOException, is ClaudeCodeLostException, is ClaudeCodeTimeoutException -> unready("Claude Code stopped answering while it was checked", "unavailable", version)
                else -> unready("Claude Code does not match the supported profile", "incompatible", version)
            }
        } finally {
            withContext(NonCancellable) {
                process?.close()
                scope.cancel()
            }
        }
        val signedIn = signedIn(launch.executable, cwd) ?: return unready("Claude Code did not report its sign-in", "unavailable", version)
        return if (signedIn) ExecutionProbe(ExecutionReadiness(true, true), "Claude Code", version, true, models = models)
        else ExecutionProbe(ExecutionReadiness(true, false, "Sign in with Claude Code", "needs_sign_in"), "Claude Code", version, false)
    }

    private suspend fun signedIn(executable: String, cwd: String): Boolean? {
        val status = command(listOf(executable, "auth", "status", "--json"), cwd)
        val loggedIn = runCatching { (ClaudeCodeJson.parseToJsonElement(status.output) as? JsonObject)?.get("loggedIn") as? JsonPrimitive }.getOrNull()
        return loggedIn?.booleanOrNull
    }

    private class CommandResult(val exit: Int, val output: String)

    private suspend fun command(argv: List<String>, cwd: String): CommandResult = coroutineScope {
        val process = launcher.start(argv, cwd, ClaudeCodeEnvironment)
        try {
            runCatching { process.outputStream.close() }
            val reader = async(io) { try { process.inputStream.readBytes().decodeToString().take(MAX_PROBE_OUTPUT) to process.waitFor() } catch (e: IOException) { "" to -1 } }
            val result = withTimeoutOrNull(probeTimeoutMillis) { reader.await() }
            if (result == null) killTree(process)
            result?.let { CommandResult(it.second, it.first) } ?: CommandResult(-1, "")
        } finally {
            killTree(process)
        }
    }

    private fun unready(reason: String, code: String, version: String? = null) = ExecutionProbe(ExecutionReadiness(true, false, reason, code), version = version, authenticated = null)

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
        val typed = config.connection as? ExecutionConnection.ClaudeCode ?: throw IllegalArgumentException("Not a Claude Code connection")
        require(registration.connectionId == config.id) { "Agent ${registration.id.value} is not bound to connection ${config.id}" }
        require(config.host == null) { "Claude Code runs on the Server's own host" }
        val cwd = requireNotNull(registration.cwd) { "Claude Code needs a working directory" }
        require(File(cwd).isAbsolute) { "The working directory must be absolute: $cwd" }
        val previous = binding.state.snapshot().externalSessionId
        val own = binding.scope + SupervisorJob(binding.scope.coroutineContext[Job])
        val requests = ClaudeCodeRequests(registration, binding, policy)
        var process: ClaudeCodeProcess? = null
        var connection: ClaudeCodeConnection? = null
        try {
            process = ClaudeCodeProcess.start(options(typed, previous).argv(), own, io, cwd, ClaudeCodeEnvironment, launcher)
            connection = ClaudeCodeConnection(process, requests, own)
            connection.initialize(PolicyHooks)
            connection.verifyHooks()
            connection.verifySettings()
            return ClaudeCodeSession(connection, binding, own, previous, stopTimeoutMillis, requests, stallMillis).also { it.start() }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                requests.close()
                connection?.close()
                process?.close()
                own.cancel()
            }
            throw e
        }
    }
}

private const val MAX_PROBE_OUTPUT = 64 * 1024

/** The probe never answers a tool call, hook or MCP request: any the CLI sends fails closed. */
private object ProbeHandler : ClaudeCodeRequestHandler {
    override suspend fun hookCallback(request: IncomingRequest.HookCallback): JsonObject = error("The probe runs no tools")
    override suspend fun canUseTool(request: IncomingRequest.CanUseTool): JsonObject = error("The probe runs no tools")
    override suspend fun mcpMessage(request: IncomingRequest.McpMessage): JsonObject = error("The probe has no MCP servers")
}
