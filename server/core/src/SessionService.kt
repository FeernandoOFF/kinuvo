package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.raise

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.server.execution.ExecutionCoordinator
import kinuvo.server.execution.serverToolAgent
import kinuvo.protocol.session.*
import kinuvo.protocol.execution.HarnessOptionCategory
import kinuvo.server.execution.modeTolerance
import co.touchlab.stately.collections.ConcurrentMutableMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Changes to a Session's settings and details, for Sessions that exist. */
class SessionService internal constructor(private val harness: AgentRuntime, private val admin: Admin, private val external: ExecutionCoordinator) {
    context(_: Raise<SessionError>)
    suspend fun requireSession(agentId: AgentId, sessionId: SessionId) {
        if (harness.store.entries(agentId, sessionId).isEmpty()) raise(SessionError.NotFound(sessionId))
    }

    /** Per-Session order for settings changes, so a read-modify-write and its live apply never interleave with another. */
    private val settingsLocks = ConcurrentMutableMap<SessionId, Mutex>()
    private suspend fun <T> settingsLock(id: SessionId, block: suspend () -> T): T = settingsLocks.block { it.getOrPut(id) { Mutex() } }.withLock { block() }

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun configure(p: ConfigureSessionParams): SessionInfo = settingsLock(p.sessionId) {
        if (external.owns(p.sessionId)) {
            external.session(p.agentId, p.sessionId)
            val saved = external.record(p.sessionId)
            require(saved.connection.connection is ExecutionConnection.Acp) { "Session settings belong to the remote Server" }
            require(p.settings == SessionSettings(approvals = p.settings.approvals)) { "Only Risk tolerance is configured for ACP Sessions" }
            return@settingsLock harness.configure(saved.registration.serverToolAgent(), p.sessionId, keepConnection(p))
        }
        val agent = admin.agent(p.agentId)
        requireSession(agent.id, p.sessionId)
        harness.configure(agent, p.sessionId, keepConnection(p))
    }

    /**
     * Settings without a Harness connection keep the Session's unless [ConfigureSessionParams.clearConnection], so
     * clients that don't know it never clear it; harness options change only through [setHarnessOption].
     */
    private suspend fun keepConnection(p: ConfigureSessionParams): SessionSettings {
        val saved = harness.store.session(p.agentId, p.sessionId).settings
        val connectionId = if (p.clearConnection) null else p.settings.connectionId ?: saved.connectionId
        return p.settings.copy(connectionId = connectionId, harnessOptions = saved.harnessOptions)
    }

    /**
     * Saves one of [SetHarnessOptionParams.connectionId]'s offered options for the Session once its open harness
     * session, if any, took it. A mode looser than the Session's Risk tolerance is refused unless that is Full.
     */
    context(_: Raise<SessionError>)
    suspend fun setHarnessOption(p: SetHarnessOptionParams): SessionInfo = settingsLock(p.sessionId) {
        requireSession(p.agentId, p.sessionId)
        val status = requireNotNull(external.registry.catalog().connections.firstOrNull { it.config.id == p.connectionId }) { "Unknown harness connection '${p.connectionId}'" }
        val option = requireNotNull(status.capabilities.options.firstOrNull { it.id == p.optionId }) { "Harness option '${p.optionId}' isn't offered by '${p.connectionId}'" }
        require(option.values.any { it.id == p.value }) { "'${p.value}' isn't a value of '${p.optionId}'" }
        val saved = harness.store.session(p.agentId, p.sessionId).settings
        if (option.category == HarnessOptionCategory.MODE) {
            val agentApprovals = harness.store.agents().firstOrNull { it.id == p.agentId }?.config?.approvals
                ?: external.registrationOrArchived(p.agentId)?.serverToolAgent()?.config?.approvals
            val tolerance = Tolerance.of(saved.approvals ?: agentApprovals ?: Tolerance.Default.id)
            require(tolerance == Tolerance.Full || modeTolerance(status.config, p.value)?.let { it <= tolerance } == true) {
                "Mode '${p.value}' allows more than this Session's Risk tolerance (${tolerance.id})"
            }
        }
        if (external.owns(p.sessionId) && external.record(p.sessionId).connection.id == p.connectionId)
            external.setOption(p.sessionId, p.optionId, p.value)
        val chosen = saved.harnessOptions[p.connectionId].orEmpty() + (p.optionId to p.value)
        val next = saved.copy(harnessOptions = saved.harnessOptions + (p.connectionId to chosen))
        if (next != saved) harness.log.append(p.agentId, p.sessionId, SessionEntry.Settings(next))
        harness.log.session(p.agentId, p.sessionId)
    }

    context(_: Raise<SessionError>)
    suspend fun update(p: UpdateSessionParams) = run {
        requireSession(p.agentId, p.sessionId)
        harness.log.updateDetails(p.agentId, p.sessionId, p.title, p.favorite, p.settled, p.seen)
    }
}
