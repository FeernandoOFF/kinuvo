package kinuvo.server

import kinuvo.protocol.session.SessionError
import kinuvo.protocol.agent.AgentError
import arrow.core.getOrElse
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.raise

import kinuvo.harness.Agent
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.routine.*
import kinuvo.protocol.session.SessionId
import kinuvo.server.routines.InvalidRoutine
import kinuvo.server.routines.NEW_SESSIONS
import kinuvo.server.routines.with

/** An Agent's Routines, checked against its Sessions and whether a Server is running to run them. */
class RoutineService internal constructor(
    private val harness: AgentRuntime,
    private val admin: Admin,
    private val sessions: SessionService,
    private val scheduling: () -> Boolean,
) {
    context(_: Raise<RoutineError>)
    suspend fun list(agentId: AgentId) = harness.routines.list(agent(agentId))

    context(_: Raise<RoutineError>)
    suspend fun create(p: CreateRoutineParams): Routine {
        val agent = agent(p.agentId)
        val spec = checkSession(agent, p.spec)
        return valid { harness.routines.create(agent, spec) }
    }

    context(_: Raise<RoutineError>)
    suspend fun update(p: UpdateRoutineParams): Routine {
        val agent = agent(p.agentId)
        val spec = checkSession(agent, p.spec)
        return valid { harness.routines.update(agent, p.routineId) { it.with(spec) } } ?: raise(RoutineError.NotFound(p.routineId))
    }

    context(_: Raise<RoutineError>)
    suspend fun run(p: RoutineParams) {
        if (!scheduling()) raise(RoutineError.NoScheduler)
        harness.routines.update(agent(p.agentId), p.routineId) { it.copy(runRequested = true) } ?: raise(RoutineError.NotFound(p.routineId))
    }

    context(_: Raise<RoutineError>)
    suspend fun remove(p: RoutineParams) {
        if (!harness.routines.remove(agent(p.agentId), p.routineId)) raise(RoutineError.NotFound(p.routineId))
    }

    context(_: Raise<RoutineError>)
    private suspend fun agent(id: AgentId): Agent = either<AgentError, Agent> { admin.agent(id) }.getOrElse { raise(RoutineError.NoAgent(id)) }

    context(_: Raise<RoutineError>)
    private suspend fun checkSession(agent: Agent, spec: RoutineSpec) = spec.also {
        val id = it.session?.takeIf { s -> s != NEW_SESSIONS } ?: return@also
        either<SessionError, Unit> { sessions.requireSession(agent.id, SessionId(id)) }.getOrElse { raise(RoutineError.NoSession(id)) }
    }

    /** Only what the spec or schedule rejects is the caller's to fix; a stored file or repository failing stays internal. */
    context(_: Raise<RoutineError>)
    private inline fun <A> valid(block: () -> A): A =
        try { block() } catch (e: InvalidRoutine) { raise(RoutineError.Invalid(e.message.orEmpty())) }
}
