package kinuvo.server

import kinuvo.protocol.agent.AgentError
import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.raise

import kinuvo.harness.Agent
import kinuvo.protocol.browser.*
import kinuvo.protocol.screen.ScreenError
import kinuvo.server.execution.ExecutionRegistry
import kinuvo.server.execution.serverToolAgent
import kotlinx.coroutines.CancellationException

/** The Browser of an Agent this Server runs, for clients. */
class BrowserAccess internal constructor(private val harness: AgentRuntime, private val registry: ExecutionRegistry, private val admin: Admin) {
    context(_: Raise<BrowserError>)
    private fun service() = harness.browser ?: raise(BrowserError.Unavailable)

    context(_: Raise<BrowserError>)
    suspend fun validate(owner: BrowserOwner): Agent {
        val registration = registry.registration(owner.agentId) ?: return either<AgentError, Agent> { admin.agent(owner.agentId) }
            .getOrElse { raise(if (it is AgentError.NotFound) BrowserError.NoAgent(it.id) else error("Unexpected $it")) }
        if (registration.remoteAgentId != null) raise(BrowserError.Managed)
        return registration.serverToolAgent()
    }

    /** Window settings are read and saved by the plugin, which words its refusals as state failures. */
    context(_: Raise<BrowserError>)
    private inline fun <T> settings(block: () -> T): T = try { block() }
    catch (e: CancellationException) { throw e }
    catch (e: IllegalStateException) { if (e is ServerException) throw e else raise(BrowserError.SettingsFailed(e.message ?: "Browser window settings unavailable")) }

    context(_: Raise<BrowserError>)
    suspend fun presentation(owner: BrowserOwner): BrowserPresentation {
        validate(owner)
        return settings { service().presentation(owner) }
    }

    context(_: Raise<BrowserError>)
    suspend fun savePresentation(request: BrowserPresentationRequest): BrowserPresentation {
        validate(request.owner)
        return settings { service().presentation(request) }
    }

    context(_: Raise<BrowserError>)
    suspend fun tabs(owner: BrowserOwner): List<BrowserTab> {
        validate(owner)
        return service().tabs(owner)
    }

    context(_: Raise<BrowserError>)
    suspend fun command(command: BrowserCommand): Nothing {
        validate(command.owner)
        raise(BrowserError.UseScreens)
    }

    /** [validate] for the Screens, which declare their own errors. */
    context(_: Raise<ScreenError>)
    suspend fun validateScreen(owner: BrowserOwner) {
        val outcome: Either<BrowserError, Agent> = either { validate(owner) }
        outcome.onLeft { failure ->
            raise(when (failure) {
                is BrowserError.NoAgent -> ScreenError.NoAgent(failure.id)
                BrowserError.Managed -> ScreenError.BrowserManaged
                BrowserError.Unavailable -> ScreenError.BrowserUnavailable
                else -> error("Unexpected $failure")
            })
        }
    }
}
