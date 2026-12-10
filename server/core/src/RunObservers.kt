package kinuvo.server

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId

/** Told of each run's lifecycle, built-in or external alike. */
interface RunObserver {
    /** Before the run is set up; throwing cancels it. */
    suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) {}
    /** A built-in run was stopped, before [ended]. */
    suspend fun cancelled(session: SessionId) {}
    suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {}
}

/** The [RunObserver]s of one Server, called synchronously in the order they were registered at assembly. */
class RunObservers {
    @Volatile private var observers = emptyList<RunObserver>()

    fun register(vararg observer: RunObserver) { observers = observers + observer }

    suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) = observers.forEach { it.started(agent, session, kind) }
    suspend fun cancelled(session: SessionId) = observers.forEach { it.cancelled(session) }
    suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) = observers.forEach { it.ended(agent, session, cancelled, error) }
}
