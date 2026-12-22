package kinuvo.server.execution

import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessSink
import kinuvo.harness.RemoteCommit
import kinuvo.harness.RemoteCursor
import kinuvo.harness.RunStore
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import io.github.oshai.kotlinlogging.KotlinLogging

private val logger = KotlinLogging.logger("kinuvo.runs")

/** How long a seal waits for a Remote terminal commit already underway before it treats the run's end as uncertain. */
internal val TERMINAL_COMMIT_WAIT = 30.seconds

/** The Session's atomic Remote checkpoint, for a run whose harness commits its turns that way. [commit] is never cancelled once it starts: it lands, or it doesn't. */
class RemotePort(val cursor: suspend () -> RemoteCursor?, val commit: suspend (List<RemoteCommit>, RemoteCursor) -> Unit)

/**
 * The runner's ports for one admitted run in one binding generation. A harness may name its turns by its own ids: a
 * [HarnessEvent.TurnStarted] with a local id aliases it to this run, and every port maps it back.
 */
internal class RunnerTurn(private val runId: RunId, private val remote: RemotePort? = null, private val deleted: () -> Boolean = { false }, private val append: suspend (List<SessionEntry>) -> Unit) {
    private val openInteractions = mutableSetOf<InteractionId>()
    private val lock = Mutex()
    private var terminal: HarnessEvent.TurnTerminal? = null
    private var sealed = false
    private val writes = mutableSetOf<Job>()
    private val terminalCommits = mutableSetOf<Job>()
    private val aliases = mutableSetOf<RunId>()
    private val activity = Channel<Unit>(Channel.CONFLATED)
    private val reported = CompletableDeferred<Unit>()
    private val revokedSignal = CompletableDeferred<Unit>()

    /** Whether the run's own RunEnded reached the log through its store, so it must not be appended again. */
    @Volatile var endedInLog = false
        private set

    /** A terminal commit that may have landed was left unresolved, so the runner appends no end of its own. */
    @Volatile var endUncertain = false
        private set

    /** Whether the harness's connection was lost, rather than the turn ending by itself. */
    @Volatile var lost = false
        private set

    /** Whether the runner still has to append the run's RunEnded: its own end is neither in the log nor possibly on its way there. */
    val needsEnd get() = !endedInLog && !endUncertain

    /** Whether the run's ports are revoked: its terminal was reported or it was sealed. */
    val revoked get() = sealed || terminal != null

    /** Names the harness's own id for this run, before its ports are published. */
    fun alias(local: RunId) { aliases += local }

    /** Returns once the harness reported the run's end or its loss. */
    suspend fun awaitReported() { reported.await() }

    /** Returns once the run's ports are revoked. */
    suspend fun awaitRevoked() { revokedSignal.await() }

    private fun RunId.mapped() = if (this in aliases) runId else this

    val events = HarnessSink { event ->
        if (event is HarnessEvent.Commit && !event.written) {
            // The harness left this write to us, in event order. It is the Session's whether or not its run is still ours: a Stop's partial output and Notice, or the tail of an earlier run.
            try { if (!deleted()) append(event.entries) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (event.runId?.mapped() == runId) lock.withLock { if (!sealed && terminal == null) { terminal = HarnessEvent.TurnTerminal(runId, RunEndOutcome.Failed("Output could not be saved: ${e.message}")); reported.complete(Unit); revokedSignal.complete(Unit) } }
            }
            activity.trySend(Unit)
            return@HarnessSink
        }
        lock.withLock {
            if (sealed || terminal != null) return@withLock
            when (event) {
                is HarnessEvent.TurnStarted -> event.local?.let { aliases += it }
                is HarnessEvent.TurnTerminal -> if (event.runId.mapped() == runId) terminal = event.copy(runId = runId)
                is HarnessEvent.Lost -> { lost = true; terminal = HarnessEvent.TurnTerminal(runId, RunEndOutcome.Failed(event.reason)) }
                else -> Unit
            }
            activity.trySend(Unit)
            if (terminal != null) { reported.complete(Unit); revokedSignal.complete(Unit) }
        }
    }

    /** Interactions already open when the turn was adopted. */
    suspend fun seed(open: Set<InteractionId>) { lock.withLock { openInteractions += open }; activity.trySend(Unit) }

    /** An open interaction is the owner's to answer, so the idle clock waits for it. */
    suspend fun interaction(event: AgentEvent) {
        val changed = lock.withLock { when (event) {
            is AgentEvent.InteractionRequested -> openInteractions.add(event.interaction.id)
            is AgentEvent.InteractionResolved -> openInteractions.remove(event.id)
            else -> false
        } }
        if (changed) activity.trySend(Unit)
    }

    /** A write the run's revocation cancels fails with [IllegalStateException], and never holds a lock while it suspends. */
    val store = object : RunStore {
        override suspend fun append(id: RunId, entries: List<SessionEntry>) {
            coroutineScope {
                val write = async(start = CoroutineStart.LAZY) { append(entries); if (entries.endsRun()) endedInLog = true }
                lock.withLock {
                    check(id.mapped() == runId && !sealed && terminal == null) { "Revoked run port" }
                    writes += write
                }
                try { write.await() }
                catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    throw IllegalStateException("Revoked run port", e)
                } finally { lock.withLock { writes -= write } }
            }
        }

        override suspend fun remoteCursor() = remote?.cursor?.invoke()

        /**
         * The checkpoint is the Session's, not the run's: it goes through after the run's terminal. A RunEnded of this run in it is the run's
         * terminal append: [seal] waits for it rather than cancel it, so the end is the checkpoint's or the runner's and never both. Once the
         * run is sealed without one, the runner's end stands and this one's is dropped.
         */
        override suspend fun commitRemote(commits: List<RemoteCommit>, cursor: RemoteCursor) {
            val port = checkNotNull(remote) { "This host does not support atomic Remote checkpoints" }
            if (commits.none { it.entries.endsRun() }) return port.commit(commits, cursor)
            val landing = Job()
            val duplicate = lock.withLock { (sealed && !endedInLog).also { if (!it) terminalCommits += landing } }
            try {
                if (duplicate) port.commit(commits.map { c -> c.copy(entries = c.entries.filterNot { it.endsThis() }) }, cursor)
                else withContext(NonCancellable) { commitTerminal(port, commits, cursor) }
            } finally {
                landing.complete()
                lock.withLock { terminalCommits -= landing }
            }
        }
    }

    /** A commit that threw may still have landed: the cursor tells. Unreadable, it is uncertain, so no second end follows. */
    private suspend fun commitTerminal(port: RemotePort, commits: List<RemoteCommit>, cursor: RemoteCursor) {
        try { port.commit(commits, cursor) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val landed = runCatching { port.cursor() == cursor }.getOrNull()
            if (landed == null) endUncertain = true
            if (landed != true) throw e
            logger.warn { "Remote terminal commit of run ${runId.value} landed but reported: ${e.message}" }
        }
        endedInLog = true
    }

    private fun SessionEntry.endsThis() = this is SessionEntry.RunEnded && this.runId == this@RunnerTurn.runId.value
    private fun List<SessionEntry>.endsRun() = any { it.endsThis() }

    /** Waits for the harness's terminal; false when [idle] passes with no event of the run and no interaction open, in which case the harness is taken as lost. A null [idle] waits for the terminal or the harness's own Lost. */
    suspend fun awaitTerminal(idle: Duration?): Boolean {
        while (!reported.isCompleted) {
            val waiting = idle == null || lock.withLock { openInteractions.isNotEmpty() }
            val heard = if (idle == null || waiting) select<Unit> { reported.onAwait { }; activity.onReceive { } }
            else withTimeoutOrNull(idle) { select<Unit> { reported.onAwait { }; activity.onReceive { } } }
            if (!waiting && heard == null) { events.emit(HarnessEvent.Lost("Harness connection lost")); return false }
        }
        return true
    }

    /**
     * Also seals failed submissions that never reported a terminal. Revocation releases the writes in flight, so a hung one never blocks it; a
     * Remote terminal commit already underway is waited for up to [TERMINAL_COMMIT_WAIT], so the runner knows whether the run has ended in the log; one that outlasts it leaves the end uncertain.
     */
    suspend fun seal(fallback: RunEndOutcome): HarnessEvent.TurnTerminal {
        val (sealedTerminal, inFlight, landing) = lock.withLock {
            sealed = true
            Triple((terminal ?: HarnessEvent.TurnTerminal(runId, fallback)).also { terminal = it }, writes.toList(), terminalCommits.toList())
        }
        revokedSignal.complete(Unit)
        inFlight.forEach { it.cancel() }
        inFlight.joinAll()
        if (withTimeoutOrNull(TERMINAL_COMMIT_WAIT) { landing.joinAll() } == null) {
            logger.warn { "Remote terminal commit of run ${runId.value} did not finish in $TERMINAL_COMMIT_WAIT; its end is uncertain" }
            endUncertain = true
        }
        return sealedTerminal
    }
}
