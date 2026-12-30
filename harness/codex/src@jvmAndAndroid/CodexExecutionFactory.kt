package kinuvo.harness.codex

import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionSession
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.STALL_MILLIS
import kinuvo.harness.SessionBinding
import kinuvo.protocol.device.Platform
import kinuvo.protocol.device.currentPlatform
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionProbe
import kinuvo.protocol.execution.ExecutionReadiness
import kinuvo.protocol.execution.HarnessConfigOption
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.HarnessModel
import kinuvo.protocol.session.SessionId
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
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Serves [ExecutionConnection.Codex] connections only, driving `codex app-server` on the Server's own host; the typed connection is read on every call.
 * Every tool call is decided by [policy] through a trusted `PreToolUse` hook. Each Session keeps a private Codex home under [homesRoot]; [launcher]
 * is the test seam for the process and [helper] the command that runs the hook helper; by default that is [javaExecutable] on a class path of its own,
 * prepared once under [helperRoot], and a Codex that could not run it is reported unavailable.
 */
class CodexExecutionFactory(
    private val io: CoroutineDispatcher,
    private val policy: HarnessPolicy,
    private val homesRoot: File,
    private val settings: CodexSettings = CodexSettings(),
    private val launcher: CodexLauncher = processLauncher(io),
    private val helper: List<String>? = null,
    private val javaExecutable: File = File(System.getProperty("java.home"), "bin/java"),
    private val helperRoot: File = File(homesRoot.absoluteFile.parentFile, "codex-helper"),
    private val stopTimeoutMillis: Long = 3_000,
    private val probeTimeoutMillis: Long = 20_000,
    private val requestTimeoutMillis: Long = 30_000,
    private val preflightTimeoutMillis: Long = 60_000,
    private val stallMillis: Long = STALL_MILLIS,
    private val temporaryDirectory: () -> File = { File(System.getProperty("java.io.tmpdir")) },
    private val windows: Boolean = currentPlatform == Platform.Windows,
) : ExecutionFactory {
    private fun codex(config: HarnessConnection): ExecutionConnection.Codex? =
        (config.connection as? ExecutionConnection.Codex)?.takeIf { config.host == null }

    private val helperCommand by lazy { helper ?: defaultHelperCommand(helperRoot, javaExecutable) }

    /** Why the hook helper can't run, null when it can: without it every tool call would be blocked. */
    private suspend fun helperProblem(): String? {
        if (helper == null && !javaExecutable.canExecute()) return NO_JAVA_REASON
        return try {
            val command = withContext(io) { helperCommand }
            if (helper == null && !withContext(io) { helperRuns(command) }) HELPER_REASON else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HELPER_REASON
        }
    }

    /** Shell, `apply_patch` and Kinuvo MCP are decided per call; hosted web search per turn (on only when the Policy allows Network without asking); images, plans and the rest are off. */
    override fun gates(config: HarnessConnection, mode: String?): HarnessGates {
        if (codex(config) == null || mode != null) return HarnessGates.Unproven
        val enabled = setOf(HarnessToolCategory.Execute, HarnessToolCategory.Edit, HarnessToolCategory.Mcp, HarnessToolCategory.Network)
        return HarnessGates(HarnessToolCategory.entries.associateWith { if (it in enabled) HarnessGate.Policy else HarnessGate.Disabled }, toolIdentity = true)
    }

    override suspend fun discover(config: HarnessConnection, cwd: String): List<HarnessConfigOption>? = if (codex(config) == null) null else emptyList()

    private fun environment(home: File) = mapOf("CODEX_HOME" to home.path)

    /** Checks the executable, version and sign-in without a model request, in a throwaway working directory and Codex home. */
    override suspend fun probe(config: HarnessConnection): ExecutionProbe {
        val connection = codex(config) ?: return unready("Not a Codex connection on this host", "unsupported")
        if (windows) return unready(WINDOWS_REASON, "unavailable")
        helperProblem()?.let { return unready(it, "unavailable") }
        val launch = try { CodexLaunchOptions(connection.executable) } catch (e: IllegalArgumentException) { return unready("The Codex connection is invalid", "incompatible") }
        val directory = withContext(io) { Files.createTempDirectory(temporaryDirectory().toPath(), "kinuvo-codex-probe").toFile() }
        return try {
            withTimeoutOrNull(probeTimeoutMillis) { check(launch, directory) } ?: unready("Codex did not answer in time", "unavailable")
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            unready("Codex could not be started", "not_found")
        } catch (e: Exception) {
            unready("Codex could not be checked", "unavailable")
        } finally {
            withContext(NonCancellable + io) { directory.deleteRecursively() }
        }
    }

    private suspend fun check(launch: CodexLaunchOptions, directory: File): ExecutionProbe {
        val reported = command(listOf(launch.executable, "--version"), directory.path)
        if (reported.exit != 0) return unready("Codex did not report its version", "unavailable")
        val version = CodexVersion.parse(reported.output)
        if (version == null || !version.supported) return unready("Codex ${version ?: "(unknown version)"} is not supported. Use ${CodexVersion.SupportedRange}", "incompatible", version?.toString())
        val ownerAuth = File(settings.ownerHome(), "auth.json")
        if (!ownerAuth.isFile) return needsSignIn(version)
        val home = File(directory, "home")
        withContext(io) { prepareCodexHome(home, ownerAuth) }
        val scope = CoroutineScope(SupervisorJob() + io)
        var process: CodexProcess? = null
        var connection: CodexConnection? = null
        try {
            process = CodexProcess.start(launch.argv(), scope, io, directory.path, environment(home), launcher)
            connection = CodexConnection(process, ProbeHandler, scope, requestTimeoutMillis)
            val reportedByServer = connection.initialize(CodexClient).version
            if (reportedByServer?.supported != true) return unready("Codex ${reportedByServer ?: "(unknown version)"} is not supported. Use ${CodexVersion.SupportedRange}", "incompatible", version.toString())
            if (connection.readAccount().needsSignIn) return needsSignIn(version)
            val managed = managedStartupHooks(connection.readConfig(directory.path), connection.readConfigRequirements())
            val readiness = if (managed) ExecutionReadiness(true, true, MANAGED_HOOKS_WARNING, "managed_startup_hooks") else ExecutionReadiness(true, true)
            return ExecutionProbe(readiness, "Codex", version.toString(), true, models = models(connection))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (process == null) throw e
            return when (e) {
                is IOException, is CodexLostException, is CodexTimeoutException -> unready("Codex stopped answering while it was checked", "unavailable", version.toString())
                else -> unready("Codex does not match the supported profile", "incompatible", version.toString())
            }
        } finally {
            withContext(NonCancellable) {
                connection?.close()
                process?.close()
                scope.cancel()
            }
        }
    }

    private fun needsSignIn(version: CodexVersion) =
        ExecutionProbe(ExecutionReadiness(true, false, "Sign in with the Codex CLI", "needs_sign_in"), "Codex", version.toString(), false)

    private class CommandResult(val exit: Int, val output: String)

    private suspend fun command(argv: List<String>, cwd: String): CommandResult = coroutineScope {
        val process = launcher.start(argv, cwd, emptyMap())
        try {
            runCatching { process.outputStream.close() }
            val reader = async(io) { try { process.inputStream.readBytes().decodeToString().take(MAX_PROBE_OUTPUT) to process.waitFor() } catch (e: IOException) { "" to -1 } }
            val result = withTimeoutOrNull(probeTimeoutMillis) { reader.await() }
            result?.let { CommandResult(it.second, it.first) } ?: CommandResult(-1, "")
        } finally {
            killTree(process)
        }
    }

    /** Only a convenience for picking one, so a CLI that can't list its models is still ready. */
    private suspend fun models(connection: CodexConnection): List<HarnessModel> = try {
        connection.listModels(MODELS_TIMEOUT_MILLIS).offered()
    } catch (e: CodexTimeoutException) {
        emptyList()
    } catch (e: CodexRpcError) {
        emptyList()
    } catch (e: CodexProtocolException) {
        emptyList()
    }

    private fun unready(reason: String, code: String, version: String? = null) = ExecutionProbe(ExecutionReadiness(true, false, reason, code), version = version, authenticated = null)

    override suspend fun sessionDeleted(sessionId: SessionId) {
        withContext(NonCancellable + io) { deleteWithoutFollowingLinks(File(homesRoot, homeName(sessionId.value))) }
    }

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
        require(registration.connectionId == config.id) { "Agent ${registration.id.value} is not bound to connection ${config.id}" }
        val typed = codex(config) ?: throw IllegalArgumentException("Not a Codex connection on this host")
        require(!windows) { WINDOWS_REASON }
        helperProblem()?.let { throw IllegalStateException(it) }
        val cwd = requireNotNull(registration.cwd) { "Codex needs a working directory" }
        require(File(cwd).isAbsolute) { "The working directory must be absolute: $cwd" }
        val options = CodexLaunchOptions(typed.executable)
        val home = File(homesRoot, homeName(binding.state.sessionId.value))
        val previous = binding.state.snapshot().externalSessionId
        val own = binding.scope + SupervisorJob(binding.scope.coroutineContext[Job])
        var session: CodexSession? = null
        try {
            val ownerAuth = File(settings.ownerHome(), "auth.json")
            withContext(io) { prepareCodexHome(home, ownerAuth) }
            val host = CodexTurnHost(home, ownerAuth, helperCommand, io, options.argv(), cwd, launcher)
            session = CodexSession(binding, own, previous, cwd, typed.model, stopTimeoutMillis, requestTimeoutMillis, preflightTimeoutMillis, io, host, CodexRequests(registration, binding, policy), stallMillis)
            return session.also { it.start() }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                session?.close()
                own.cancel()
            }
            throw e
        }
    }
}

private const val MAX_PROBE_OUTPUT = 64 * 1024
private const val MANAGED_HOOKS_WARNING = "Managed Codex hooks may run outside Kinuvo's Policy"
private const val WINDOWS_REASON = "Native Codex isn't supported on Windows yet"
private const val NO_JAVA_REASON = "This Kinuvo install has no Java launcher for Codex's hook helper"
private const val HELPER_REASON = "Kinuvo could not prepare Codex's hook helper"
private const val HELPER_CHECK_SECONDS = 15L

/** Runs the helper once with no endpoint: a working helper blocks, exiting 2 with its reason; a launcher the OS refuses (unsigned, missing entitlement) does not. */
private fun helperRuns(command: List<String>): Boolean {
    val process = ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null"))).redirectErrorStream(true).start()
    return try {
        process.waitFor(HELPER_CHECK_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 2 && "could not decide" in process.inputStream.bufferedReader().readText()
    } finally {
        process.destroyForcibly()
    }
}

private const val MODELS_TIMEOUT_MILLIS = 5_000L

/** The probe never answers an approval: any Codex sends is an error reply. */
private object ProbeHandler : CodexRequestHandler {
    override suspend fun commandApproval(request: CommandApprovalRequest): ApprovalDecision = error("The probe runs no tools")
    override suspend fun fileChangeApproval(request: FileChangeApprovalRequest): ApprovalDecision = error("The probe runs no tools")
    override suspend fun mcpElicitation(request: McpElicitationRequest) = false
}
