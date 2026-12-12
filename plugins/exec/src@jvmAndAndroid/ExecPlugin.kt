package kinuvo.plugins.exec

import kinuvo.sources.Sources
import kinuvo.harness.Agent
import kinuvo.harness.ExecModes
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.InstructionSection
import kinuvo.server.plugin.PluginTools
import kinuvo.server.plugin.RunContext
import kinuvo.server.plugin.ARTIFACT_MAX_CHARS
import kinuvo.server.plugin.SecretResolver
import kinuvo.server.plugin.PluginStorage
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kinuvo.server.plugin.ExecCheck
import kinuvo.server.plugin.AttachmentStager
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.agent.ExecTestResult
import kinuvo.protocol.capability.ExecutionLocation
import kinuvo.protocol.capability.Integration
import kinuvo.protocol.capability.IntegrationOptions
import kinuvo.protocol.plugin.PluginDefinition
import kinuvo.protocol.capability.ResolvedTool
import kinuvo.protocol.capability.ServerFeature
import kinuvo.protocol.agent.AgentId
import kotlin.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable

/** Shell, file and process tools on each Agent's exec backend, started on first use. */
class ExecPlugin(
    private val files: PluginStorage,
    private val sources: Sources,
    private val secrets: SecretResolver = SecretResolver.None,
    private val host: (suspend (workspace: List<String>) -> ExecBackend)? = null,
) : ServerPlugin {
    override val definition = PluginDefinition("kinuvo.exec", "Shell and files")
    override val features = setOf(ServerFeature.Shell)
    private val lock = Mutex()
    private val backends = mutableMapOf<AgentId, ExecBackend?>()
    private val states = mutableMapOf<AgentId, CapabilityState>()

    override suspend fun prepare(run: RunContext, activate: Boolean): PluginTools {
        val agent = run.agent
        if (agent.config.exec == "none") return PluginTools()
        val preview = object : ExecBackend(agent.config.workspace.ifEmpty { listOf("/") }, sources.dispatchers.io) {
            override val label = agent.config.ssh?.host ?: agent.config.exec
            override suspend fun execScript(script: String, cwd: String, stdin: String?, timeout: Duration, maxChars: Int): ExecResult =
                error("Inspection cannot execute commands")
        }
        val cached = lock.withLock { backends[agent.id] to states[agent.id] }
        val definitions = execTools(cached.first ?: preview)
        val state = when {
            agent.config.workspace.isEmpty() && !(host != null && agent.config.exec == ExecModes.HOST) -> CapabilityState.unavailable("Exec needs at least one Workspace folder")
            agent.config.exec == "ssh" && agent.config.ssh == null -> CapabilityState.unavailable("SSH settings are missing")
            else -> cached.second ?: CapabilityState.unknown("Exec backend has not been checked")
        }
        val result = if (!activate) PluginTools(definitions) else try {
            PluginTools(backend(agent)?.let(::execTools).orEmpty())
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { PluginTools(warnings = listOf("Exec backend unavailable: ${e.message}")) }
        val resolved = if (!activate) state else if (result.tools.isEmpty()) CapabilityState.unavailable(result.warnings.firstOrNull() ?: "Exec backend unavailable") else CapabilityState()
        if (activate) lock.withLock { states[agent.id] = resolved }
        return result.copy(catalog = definitions.map { ResolvedTool(it.descriptor.name,
            location = if (agent.config.exec == "ssh") ExecutionLocation.External else ExecutionLocation.ServerHost,
            target = agent.config.ssh?.host,
            state = resolved) })
    }

    override val integrations = mapOf(Integration.Exec to setOf(
        IntegrationOptions.EXEC_HOST, IntegrationOptions.EXEC_CONTAINER, IntegrationOptions.EXEC_SSH))

    override val execCheck = ExecCheck { agent, command ->
        val backend = try {
            ExecBackends.create(agent, files, sources.dispatchers.io, secrets, check = true, host = host) ?: return@ExecCheck ExecTestResult(error = "Choose where the shell runs")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { return@ExecCheck ExecTestResult(error = e.message) }
        try {
            val files = backend.run("ls -1Ap", null, CHECK_TIMEOUT)
            check(files.exitCode == 0) { files.output.trim().ifEmpty { "Could not list ${backend.roots.first()}" } }
            val result = command?.let { backend.run(it, null, CHECK_TIMEOUT) }
            ExecTestResult(backend.label, files.output.lines().filter { it.isNotBlank() }.take(200),
                command, result?.output, result?.exitCode)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { ExecTestResult(backend.label, error = e.message) }
        finally { if (backend is ContainerBackend) kotlinx.coroutines.withContext(NonCancellable) { runCatching { backend.remove() } } }
    }

    override val attachmentStager = AttachmentStager { agent, name, bytes -> backend(agent)?.stage(name, bytes) }

    override suspend fun instructions(agent: Agent): InstructionSection? =
        try { backend(agent)?.instructions } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    override suspend fun readFile(agent: Agent, path: String): String? = backend(agent)?.read(path, ARTIFACT_MAX_CHARS, whole = true)

    override suspend fun readFileBytes(agent: Agent, path: String, maxBytes: Int): ByteArray? = backend(agent)?.readBytes(path, maxBytes)

    override suspend fun listFiles(agent: Agent, path: String, limit: Int): List<String>? = backend(agent)?.list(path, null, limit)

    override suspend fun release(agentId: AgentId) {
        lock.withLock { states.remove(agentId); backends.remove(agentId) }?.close()
    }

    override suspend fun close() {
        val all = lock.withLock { backends.values.toList().also { backends.clear(); states.clear() } }
        all.forEach { runCatching { it?.close() } }
    }

    private companion object {
        val CHECK_TIMEOUT = Duration.parse("30s")
    }

    private suspend fun backend(agent: Agent): ExecBackend? = lock.withLock {
        backends.getOrPut(agent.id) { ExecBackends.create(agent, files, sources.dispatchers.io, secrets, host = host) }
    }
}
