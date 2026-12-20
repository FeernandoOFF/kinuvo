package kinuvo.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.CancellationException
import kotlin.concurrent.Volatile

private val logger = KotlinLogging.logger("kinuvo.server")

/**
 * Told of each run's lifecycle, built-in or external alike. Calls are synchronous, in registration order, while the
 * Session is still reserved: [started] before the run is set up, [cancelled] and [ended] before its reservation is
 * released and its own completion (queue, steering, next delivery) runs.
 */
interface RunObserver {
    /** Before the run is set up; throwing cancels it and skips the observers after this one. */
    suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) {}
    /** A run was stopped, built-in or external, before [ended]. A failure is logged and doesn't reach other observers or the run. */
    suspend fun cancelled(session: SessionId) {}
    /** The run ended. A failure is logged and doesn't reach other observers or the run. */
    suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) {}
}

/** The [RunObserver]s of one Server, registered at assembly. */
class RunObservers {
    @Volatile private var observers = emptyList<RunObserver>()

    fun register(vararg observer: RunObserver) { observers = observers + observer }

    suspend fun started(agent: AgentId, session: SessionId, kind: Runs.Kind) = observers.forEach { it.started(agent, session, kind) }
    suspend fun cancelled(session: SessionId) = each("cancelled", session) { it.cancelled(session) }
    suspend fun ended(agent: AgentId, session: SessionId, cancelled: Boolean, error: String?) = each("ended", session) { it.ended(agent, session, cancelled, error) }

    private suspend fun each(event: String, session: SessionId, call: suspend (RunObserver) -> Unit) = observers.forEach { observer ->
        try { call(observer) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { logger.error(e) { "Run observer failed on $event in Session $session" } }
    }
}
