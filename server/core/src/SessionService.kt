package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.raise

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.server.execution.ExecutionCoordinator
import kinuvo.server.execution.serverToolAgent
import kinuvo.protocol.session.*

/** Changes to a Session's settings and details, for Sessions that exist. */
class SessionService internal constructor(private val harness: AgentRuntime, private val admin: Admin, private val external: ExecutionCoordinator) {
    context(_: Raise<SessionError>)
    suspend fun requireSession(agentId: AgentId, sessionId: SessionId) {
        if (harness.store.entries(agentId, sessionId).isEmpty()) raise(SessionError.NotFound(sessionId))
    }

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun configure(p: ConfigureSessionParams): SessionInfo {
        if (external.owns(p.sessionId)) {
            external.session(p.agentId, p.sessionId)
            val saved = external.record(p.sessionId)
            require(saved.connection.connection is ExecutionConnection.Acp) { "Session settings belong to the remote Server" }
            require(p.settings == SessionSettings(approvals = p.settings.approvals)) { "Only Risk tolerance is configured for ACP Sessions" }
            return harness.configure(saved.registration.serverToolAgent(), p.sessionId, keepConnection(p))
        }
        val agent = admin.agent(p.agentId)
        requireSession(agent.id, p.sessionId)
        return harness.configure(agent, p.sessionId, keepConnection(p))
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

    /** Saves one of [SetHarnessOptionParams.connectionId]'s offered options for the Session, applied live when its harness session is open. */
    context(_: Raise<SessionError>)
    suspend fun setHarnessOption(p: SetHarnessOptionParams): SessionInfo {
        requireSession(p.agentId, p.sessionId)
        val offered = external.registry.catalog().connections.firstOrNull { it.config.id == p.connectionId }?.capabilities?.options.orEmpty()
        val option = requireNotNull(offered.firstOrNull { it.id == p.optionId }) { "Harness option '${p.optionId}' isn't offered by '${p.connectionId}'" }
        require(option.values.any { it.id == p.value }) { "'${p.value}' isn't a value of '${p.optionId}'" }
        val saved = harness.store.session(p.agentId, p.sessionId).settings
        val chosen = saved.harnessOptions[p.connectionId].orEmpty() + (p.optionId to p.value)
        val next = saved.copy(harnessOptions = saved.harnessOptions + (p.connectionId to chosen))
        if (next != saved) harness.log.append(p.agentId, p.sessionId, SessionEntry.Settings(next))
        if (external.owns(p.sessionId) && external.record(p.sessionId).connection.id == p.connectionId)
            external.setOption(p.sessionId, p.optionId, p.value)
        return harness.log.session(p.agentId, p.sessionId)
    }

    context(_: Raise<SessionError>)
    suspend fun update(p: UpdateSessionParams) = run {
        requireSession(p.agentId, p.sessionId)
        harness.log.updateDetails(p.agentId, p.sessionId, p.title, p.favorite, p.settled, p.seen)
    }
}
