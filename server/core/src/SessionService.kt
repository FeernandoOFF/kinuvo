package kinuvo.server

import kinuvo.protocol.agent.AgentError
import arrow.core.raise.Raise
import arrow.core.raise.context.raise

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.server.execution.ExecutionBindings
import kinuvo.server.execution.localExternal
import kinuvo.server.execution.serverToolAgent
import kinuvo.protocol.session.*
import kinuvo.protocol.execution.HarnessOptionCategory

/** Changes to a Session's settings and details, for Sessions that exist. */
class SessionService internal constructor(private val harness: AgentRuntime, private val admin: Admin, private val external: ExecutionBindings) {
    context(_: Raise<SessionError>)
    suspend fun requireSession(agentId: AgentId, sessionId: SessionId) {
        if (harness.store.entries(agentId, sessionId).isEmpty()) raise(SessionError.NotFound(sessionId))
    }

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun configure(p: ConfigureSessionParams): SessionInfo {
        if (external.isBound(p.sessionId)) {
            external.session(p.agentId, p.sessionId)
            val saved = external.record(p.sessionId)
            require(saved.connection.connection.localExternal) { "Session settings belong to the remote Server" }
            require(p.settings == SessionSettings(approvals = p.settings.approvals)) { "Only Risk tolerance is configured for external Sessions" }
            return harness.updateSettings(saved.registration.serverToolAgent(), p.sessionId) { keepConnection(p, it) }
        }
        val agent = admin.agent(p.agentId)
        requireSession(agent.id, p.sessionId)
        return harness.updateSettings(agent, p.sessionId) { keepConnection(p, it) }
    }

    /**
     * Settings without a Harness connection keep the Session's unless [ConfigureSessionParams.clearConnection], so
     * clients that don't know it never clear it; harness options change only through [setHarnessOption].
     */
    private fun keepConnection(p: ConfigureSessionParams, saved: SessionSettings): SessionSettings {
        val connectionId = if (p.clearConnection) null else p.settings.connectionId ?: saved.connectionId
        return p.settings.copy(connectionId = connectionId, harnessOptions = saved.harnessOptions, policyCeiling = saved.policyCeiling)
    }

    /**
     * Saves one of [SetHarnessOptionParams.connectionId]'s offered options for the Session once its open harness
     * session, if any, took it. A mode looser than the Session's Risk tolerance is refused.
     */
    context(_: Raise<SessionError>)
    suspend fun setHarnessOption(p: SetHarnessOptionParams): SessionInfo {
        requireSession(p.agentId, p.sessionId)
        val status = requireNotNull(external.registry.catalog().connections.firstOrNull { it.config.id == p.connectionId }) { "Unknown harness connection '${p.connectionId}'" }
        val option = requireNotNull(status.capabilities.options.firstOrNull { it.id == p.optionId }) { "Harness option '${p.optionId}' isn't offered by '${p.connectionId}'" }
        require(option.values.any { it.id == p.value }) { "'${p.value}' isn't a value of '${p.optionId}'" }
        val agent = requireNotNull(harness.store.agents().firstOrNull { it.id == p.agentId } ?: external.registrationOrArchived(p.agentId)?.serverToolAgent()) { "Unknown Agent" }
        return harness.updateSettings(agent, p.sessionId) { saved ->
            if (option.category == HarnessOptionCategory.MODE) {
                external.requireMode(status.config, p.value)
            }
            val chosen = saved.harnessOptions[p.connectionId].orEmpty() + (p.optionId to p.value)
            val next = external.clampModes(agent, saved.copy(harnessOptions = saved.harnessOptions + (p.connectionId to chosen)), p.sessionId)
            if (external.isBound(p.sessionId) && external.record(p.sessionId).connection.id == p.connectionId)
                external.setOption(p.sessionId, p.optionId, p.value)
            next
        }
    }

    context(_: Raise<SessionError>)
    suspend fun update(p: UpdateSessionParams) = run {
        requireSession(p.agentId, p.sessionId)
        harness.log.updateDetails(p.agentId, p.sessionId, p.title, p.favorite, p.settled, p.seen)
    }
}
