package kinuvo.server

import arrow.core.getOrElse
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.raise
import kinuvo.protocol.agent.AgentError
import kinuvo.protocol.session.SessionError
import kinuvo.server.execution.InputNotReady
import kotlinx.coroutines.CancellationException

/** Runs [block] for a request naming an Agent: one the Server doesn't have is [SessionError.NoAgent]. */
context(_: Raise<SessionError>)
inline fun <A> forAgent(block: context(Raise<AgentError>) () -> A): A =
    either(block).getOrElse { raise(if (it is AgentError.NotFound) SessionError.NoAgent(it.id) else error("Unexpected $it")) }

/**
 * Runs [block] where the caller's input or the Session's state can be refused: a rejected `require` is
 * [SessionError.Invalid], a harness that can't take the input [SessionError.NotReady], and a refused `check` [SessionError.Conflict].
 */
context(_: Raise<SessionError>)
inline fun <A> refusing(block: () -> A): A =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: ServerException) {
        throw e
    } catch (e: InputNotReady) {
        raise(SessionError.NotReady(e.message ?: "Chat isn't ready"))
    } catch (e: IllegalArgumentException) {
        raise(SessionError.Invalid(e.message ?: "Invalid request"))
    } catch (e: IllegalStateException) {
        raise(SessionError.Conflict(e.message ?: "The Session can't do that now"))
    }
