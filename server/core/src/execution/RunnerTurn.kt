package kinuvo.server.execution

import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessSink
import kinuvo.harness.RunStore
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The runner's ports for one admitted run in one binding generation. */
internal class RunnerTurn(private val runId: RunId, private val append: suspend (List<SessionEntry>) -> Unit) {
    private val lock = Mutex()
    private var terminal: HarnessEvent.TurnTerminal? = null
    private var sealed = false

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

    val store = RunStore { id, entries ->
        lock.withLock {
            check(id == runId && !sealed && terminal == null) { "Revoked run port" }
            append(entries)
        }
    }

    /** Also seals failed submissions that never reported a terminal. Revocation waits for in-flight store IO. */
    suspend fun seal(fallback: RunEndOutcome): HarnessEvent.TurnTerminal = lock.withLock {
        sealed = true
        (terminal ?: HarnessEvent.TurnTerminal(runId, fallback)).also { terminal = it }
    }
}
