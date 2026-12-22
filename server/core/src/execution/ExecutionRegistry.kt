package kinuvo.server.execution

import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Connections that start a harness on this Server's machine, in the registered working folder. */
val ExecutionConnection.localExternal get() = this is ExecutionConnection.Acp || this is ExecutionConnection.ClaudeCode || this is ExecutionConnection.Codex

private fun String.argumentLike() = isBlank() || startsWith("-") || '\u0000' in this

/** Configuration is distinct from live capability negotiation. No executable is launched by CRUD. */
class ExecutionRegistry(initial: ExecutionCatalog = ExecutionCatalog(emptyList(), emptyList()), private val persist: (ExecutionCatalog) -> Unit = {}) {
    private val lock = Mutex()
    private val connections = linkedMapOf<String, HarnessConnectionStatus>()
    private val agents = linkedMapOf<AgentId, AgentRegistration>()

    init {
        initial.connections.forEach { connections[it.config.id] = it.copy(readiness = ExecutionReadiness(true, false, "Not connected")) }
        initial.agents.forEach { agents[it.id] = it }
    }
    private fun save() = persist(ExecutionCatalog(connections.values.toList(), agents.values.toList()))
    suspend fun registration(id: AgentId) = lock.withLock { agents[id]?.takeUnless { it.archived } }
    suspend fun configured(agentId: AgentId) = lock.withLock { connections.getValue(agents.getValue(agentId).connectionId).config }

    suspend fun catalog() = lock.withLock { ExecutionCatalog(connections.values.toList(), agents.values.toList()) }

    suspend fun save(config: HarnessConnection): HarnessConnectionStatus = lock.withLock {
        require(config.id.isNotBlank() && config.name.isNotBlank())
        when (val c = config.connection) {
            is ExecutionConnection.Acp -> require(c.command.isNotEmpty() && c.command.all { it.isNotBlank() })
            is ExecutionConnection.ClaudeCode -> require(!c.executable.argumentLike() && c.model?.argumentLike() != true) { "Invalid Claude Code executable or model" }
            is ExecutionConnection.Codex -> require(!c.executable.argumentLike() && c.model?.argumentLike() != true) { "Invalid Codex executable or model" }
            is ExecutionConnection.Remote -> require(c.serverId.isNotBlank())
            ExecutionConnection.BuiltIn -> error("The built-in harness is not configurable")
        }
        HarnessConnectionStatus(config, ExecutionReadiness(true, false, "Connection has not been negotiated")).also { connections[config.id] = it; save() }
    }

    suspend fun register(agent: AgentRegistration): AgentRegistration = lock.withLock {
        require(Regex("[a-z0-9][a-z0-9-]{0,31}").matches(agent.id.value) && agent.name.isNotBlank())
        require(agent.connectionId in connections) { "Unknown execution connection" }
        when (connections.getValue(agent.connectionId).config.connection) {
            is ExecutionConnection.Acp, is ExecutionConnection.ClaudeCode, is ExecutionConnection.Codex -> require(agent.cwd?.let { absoluteExecutionPath(it) } == true) { "Working folder must be absolute" }
            is ExecutionConnection.Remote -> require(!agent.remoteAgentId.isNullOrBlank()) { "Select a remote Agent" }
            ExecutionConnection.BuiltIn -> error("The built-in harness runs Kinuvo Agents")
        }
        agent.also { agents[it.id] = it; save() }
    }

    suspend fun removeAgent(id: AgentId) = lock.withLock { agents[id]?.let { agents[id] = it.copy(archived = true) }; save(); Unit }

    suspend fun removeConnection(id: String) = lock.withLock {
        require(agents.values.none { it.connectionId == id && !it.archived }) { "Connection is used by an Agent" }
        connections.remove(id)
        save()
        Unit
    }

    /**
     * Keeps the options last reported when this negotiation reported none, e.g. before a native session started, and an
     * option's known default when this one has no current value (a resumed session's value isn't the default).
     */
    suspend fun negotiated(id: String, capabilities: ExecutionCapabilities) = lock.withLock {
        val status = requireNotNull(connections[id])
        val known = status.capabilities.options.associateBy { it.id }
        val next = capabilities.copy(options = capabilities.options.map { it.copy(current = it.current ?: known[it.id]?.current) }.ifEmpty { status.capabilities.options })
        connections[id] = status.copy(readiness = ExecutionReadiness(true, true), capabilities = next)
        if (status.capabilities != next) save()
    }

    suspend fun online(id: String) = lock.withLock {
        val status = connections.getValue(id)
        connections[id] = status.copy(readiness = ExecutionReadiness(true, true))
    }

    suspend fun offline(id: String, reason: String, reasonCode: String = "host_offline") = lock.withLock {
        val status = requireNotNull(connections[id])
        connections[id] = status.copy(readiness = ExecutionReadiness(true, false, reason, reasonCode))
    }

    /** Lookup never falls back to another Server or Agent. */
    suspend fun route(agentId: AgentId): HarnessConnection = lock.withLock {
        val agent = checkNotNull(agents[agentId]) { "Unknown external Agent" }
        check(!agent.archived) { "Agent registration archived" }
        val status = requireNotNull(connections[agent.connectionId])
        check(status.readiness.online) { status.readiness.reason ?: "Execution is offline" }
        status.config
    }
}

internal fun absoluteExecutionPath(path: String, platform: Platform = currentPlatform): Boolean {
    if ('\u0000' in path) return false
    if (platform != Platform.Windows) return path.startsWith("/")
    val normalized = path.replace('\\', '/')
    if (normalized.length >= 3 && normalized[0].isLetter() && normalized[1] == ':' && normalized[2] == '/') return true
    val parts = normalized.removePrefix("//").split('/')
    return normalized.startsWith("//") && parts.size >= 2 && parts[0].isNotBlank() && parts[1].isNotBlank()
}
