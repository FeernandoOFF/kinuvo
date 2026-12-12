package kinuvo.server

import kinuvo.protocol.agent.AgentError
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.raise

import kinuvo.harness.Agent
import kinuvo.protocol.browser.*
import kinuvo.protocol.screen.ScreenError
import kinuvo.server.execution.ExecutionRegistry
import kinuvo.server.execution.serverToolAgent

/** The Browser of an Agent this Server runs, for clients. */
class BrowserAccess internal constructor(private val harness: AgentRuntime, private val registry: ExecutionRegistry, private val admin: Admin) {
    context(_: Raise<BrowserError>)
    private fun service() = harness.browser ?: raise(BrowserError.Unavailable)

    context(_: Raise<BrowserError>, _: Raise<AgentError>)
    suspend fun validate(owner: BrowserOwner): Agent {
        val registration = registry.registration(owner.agentId) ?: return admin.agent(owner.agentId)
        if (registration.remoteAgentId != null) raise(BrowserError.Managed)
        return registration.serverToolAgent()
    }

    context(_: Raise<BrowserError>, _: Raise<AgentError>)
    suspend fun presentation(owner: BrowserOwner): BrowserPresentation {
        validate(owner)
        return service().presentation(owner)
    }

    context(_: Raise<BrowserError>, _: Raise<AgentError>)
    suspend fun savePresentation(request: BrowserPresentationRequest): BrowserPresentation {
        validate(request.owner)
        return service().presentation(request)
    }

    context(_: Raise<BrowserError>, _: Raise<AgentError>)
    suspend fun tabs(owner: BrowserOwner): List<BrowserTab> {
        validate(owner)
        return service().tabs(owner)
    }

    context(_: Raise<BrowserError>, _: Raise<AgentError>)
    suspend fun command(command: BrowserCommand): Nothing {
        validate(command.owner)
        raise(BrowserError.UseScreens)
    }

    /** [validate] for the Screens, which declare their own errors. */
    context(_: Raise<ScreenError>)
    suspend fun validateScreen(owner: BrowserOwner) {
        val outcome = either<AgentError, Either<BrowserError, Agent>> { either { validate(owner) } }
        outcome.fold(
            { raise(if (it is AgentError.NotFound) ScreenError.NoAgent(it.id) else error("Unexpected $it")) },
            { it.onLeft { failure -> raise(when (failure) {
                BrowserError.Managed -> ScreenError.BrowserManaged
                BrowserError.Unavailable -> ScreenError.BrowserUnavailable
                else -> error("Unexpected $failure")
            }) } },
        )
    }
}
