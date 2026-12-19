package kinuvo.server.execution

import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessSink
import kinuvo.harness.RunStore
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The runner's ports for one admitted run in one binding generation. */
internal class RunnerTurn(private val runId: RunId, private val append: suspend (List<SessionEntry>) -> Unit) {
    private val lock = Mutex()
    private var terminal: HarnessEvent.TurnTerminal? = null
    private var sealed = false
    private val writes = mutableSetOf<Job>()

    /** Whether the run's ports are revoked: its terminal was reported or it was sealed. */
    val revoked get() = sealed || terminal != null

    val events = HarnessSink { event ->
        lock.withLock {
            if (sealed || terminal != null) return@withLock
            when (event) {
                is HarnessEvent.TurnTerminal -> if (event.runId == runId) terminal = event
                is HarnessEvent.Lost -> terminal = HarnessEvent.TurnTerminal(runId, RunEndOutcome.Failed(event.reason))
                else -> Unit
            }
        }
    }

    /** A write the run's revocation cancels fails with [IllegalStateException], and never holds a lock while it suspends. */
    val store = RunStore { id, entries ->
        coroutineScope {
            val write = async(start = CoroutineStart.LAZY) { append(entries) }
            lock.withLock {
                check(id == runId && !sealed && terminal == null) { "Revoked run port" }
                writes += write
            }
            try { write.await() }
            catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
                throw IllegalStateException("Revoked run port", e)
            } finally { lock.withLock { writes -= write } }
        }
    }

    /** Also seals failed submissions that never reported a terminal. Revocation releases the writes in flight, so a hung one never blocks it. */
    suspend fun seal(fallback: RunEndOutcome): HarnessEvent.TurnTerminal {
        val (sealedTerminal, inFlight) = lock.withLock {
            sealed = true
            (terminal ?: HarnessEvent.TurnTerminal(runId, fallback)).also { terminal = it } to writes.toList()
        }
        inFlight.forEach { it.cancel() }
        inFlight.joinAll()
        return sealedTerminal
    }
}
