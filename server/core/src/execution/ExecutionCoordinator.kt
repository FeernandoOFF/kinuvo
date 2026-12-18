package kinuvo.server.execution


import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.harness.liveVoiceInstructions
import kinuvo.harness.*
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.server.storage.SessionCommitConflict
import kinuvo.server.SessionLog
import kinuvo.server.RunObservers
import kinuvo.server.Runs
import kinuvo.server.Tolerance
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.time.TimeSource
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger("kinuvo.harness.execution")

fun AgentRegistration.serverToolAgent() = Agent(id, name, AgentConfig(workspace = listOfNotNull(cwd)))

@Serializable
data class ExternalSession(val agentId: AgentId, val connectionId: String, val snapshot: ExecutionSnapshot)

class ExecutionCoordinator(
    val registry: ExecutionRegistry,
    private val factory: ExecutionFactory?,
    private val scope: CoroutineScope,
    private val log: SessionLog,
    private val recovery: ExecutionRecoveryStore,
    private val resolve: (String) -> AttachmentData = { error("Attachments unavailable") },
    private val readinessChanged: suspend () -> Unit = {},
    private val toolCatalog: suspend (Agent, SessionId?) -> List<ResolvedTool> = { _, _ -> emptyList() },
    private val observers: RunObservers = RunObservers(),
    private val policyCeiling: suspend (Agent, SessionSettings) -> PolicyCeiling = { agent, _ -> PolicyCeiling(tolerance = agent.config.approvals) },
    private val policyAdmission: suspend (Agent, SessionSettings, HarnessGates) -> String? = { _, _, _ -> null },
) : ExecutionDispatch {
    private val lock = Mutex()
    private val journal = Mutex()
    /** Populated by [reload] before [recover] runs, e.g. at Server startup. */
    private val records = mutableMapOf<SessionId, ExecutionRecovery>()
    private val live = mutableMapOf<SessionId, ExecutionSession>()
    private val states = mutableMapOf<SessionId, ExecutionState>()
    private val brokers = mutableMapOf<SessionId, ExecutionBroker>()
    private val dispatch = mutableMapOf<SessionId, Job>()
    private class Turn(val generation: String, val nativeRef: suspend () -> String?) {
        val done = CompletableDeferred<Unit>()
        val submitted = CompletableDeferred<Boolean>()
        var cancelled = false
        var rejected = false
        var finishing = false
        /** Its RunEnded is written or being written, by its finish, a failed send or a drain that gave up on it. */
        var sealed = false
        /** Its terminal phase was published, by its finish or by a drain that gave up on it. */
        var published = false
        var runId: String? = null
    }
    private val turns = mutableMapOf<SessionId, Turn>()
    /** How long closing waits for an old turn's finish before sealing it itself. */
    internal var drainTimeout = 10.seconds
    /** Test seam: true drops a terminal event before it reaches its turn, as if it never came. */
    internal var dropsTerminal: (ExecutionPhase) -> Boolean = { false }

    internal suspend fun isActive(id: SessionId) = lock.withLock { id in turns }

    suspend fun join(id: SessionId) { lock.withLock { turns[id] }?.done?.await() }

    @OptIn(DelicateCoroutinesApi::class)
    private suspend fun finish(agent: AgentId, id: SessionId, generation: String, nativeRef: () -> String?, lost: Boolean, terminal: AgentEvent.ExecutionPhaseChanged) {
        if (dropsTerminal(terminal.phase)) return
        val finishing = lock.withLock {
            // Another generation's turn, or a newer execution: a late terminal event of a replaced one changes neither.
            if (states[id]?.let { it.generation != generation } == true && turns[id]?.generation != generation) return
            val turn = turns[id]?.takeIf { it.generation == generation } ?: return@withLock null
            if (turn.finishing) return
            turn.finishing = true
            Triple(turn, turn.cancelled, turn.rejected)
        }
        if (finishing == null) { log.publish(agent, id, terminal); return }
        val (turn, cancelled, rejected) = finishing
        scope.launch(start = CoroutineStart.ATOMIC) {
            try {
                val completion = log.completion(id)
                // The run's outcome is written before its observers, so a slow observer never leaves it to the drain.
                withContext(NonCancellable) {
                    lock.withLock { turn.runId?.takeUnless { turn.sealed }?.also { turn.sealed = true } }?.let { runId -> runCatching {
                        val outcome = when {
                            cancelled || (completion as? AgentEvent.RunFinished)?.cancelled == true -> RunEndOutcome.Cancelled
                            lost -> RunEndOutcome.Failed("Harness connection lost")
                            rejected -> RunEndOutcome.Failed("Rejected by the harness")
                            completion is AgentEvent.RunError -> RunEndOutcome.Failed(completion.message)
                            else -> RunEndOutcome.Completed
                        }
                        if (runId !in pendingRemoteRuns(id))
                            log.appendAll(agent, id, listOf(SessionEntry.RunEnded(runId, outcome, nativeRef = nativeRef())))
                    }.onFailure { logger.warn { "run.end.unsaved session=${id.value} run=$runId: ${it.message}" } } }
                }
                if (rejected && !cancelled && !lost) return@launch
                val error = (completion as? AgentEvent.RunError)?.message
                    ?: if (lost) "Harness connection lost" else null
                observers.ended(agent, id, cancelled || (completion as? AgentEvent.RunFinished)?.cancelled == true, error)
            } finally {
                // Terminal event before release, so a turn waiting in join() cannot publish Running ahead of it. Checked
                // after its observers: a drain that gave up on this turn published already, and a newer execution owns the phase.
                withContext(NonCancellable) {
                    val publish = lock.withLock { !turn.published.also { turn.published = true } && states[id].let { it == null || it.generation == generation } }
                    try { if (publish) log.publish(agent, id, terminal) } finally { release(id, turn) }
                }
            }
        }
    }

    private suspend fun release(id: SessionId, turn: Turn) {
        lock.withLock { if (turns[id] === turn) turns.remove(id) }
        turn.submitted.complete(false)
        turn.done.complete(Unit)
    }

    private val opening = mutableSetOf<SessionId>()

    suspend fun reload() { val loaded = recovery.load(); lock.withLock { records.clear(); records.putAll(loaded.associateBy { it.sessionId }) } }

    suspend fun recover() {
        for (saved in records.values.toList()) {
            try {
                var r = saved
                val entries = r.admission.ifEmpty { listOfNotNull(r.inputCheckpoint ?: r.reportCheckpoint) }.toMutableList()
                for (submission in r.submissions.keys - r.acceptedSubmissions) {
                    entries += SessionEntry.Notice("submission-uncertain:$submission", "submission_uncertain", "The harness did not confirm this submission before the connection ended. It was not resent.")
                }
                r = r.copy(inputCheckpoint = null, reportCheckpoint = null, admission = emptyList(), lost = true)
                val output = if (r.checkpoint.isNotEmpty()) r.checkpoint
                    else if (r.draft.isNotEmpty() && r.pendingRemoteRuns.isEmpty()) listOf(interrupted(r)) else emptyList()
                if (output.isNotEmpty()) r = r.copy(checkpoint = emptyList(), draft = emptyList())
                suspend fun commit(output: List<SessionEntry>) {
                    val terminals = log.interruptedRuns(r.agentId, r.sessionId, log.entries(r.agentId, r.sessionId) + entries + output, excludeRuns = r.pendingRemoteRuns)
                    save(r, entries + output + terminals)
                }
                try { commit(output) }
                catch (e: SessionCommitConflict) {
                    if (saved.checkpoint.isEmpty()) throw e
                    commit(listOf(SessionEntry.Notice("conflict:${r.generation}", "commit_conflict", "Execution output conflicts with saved history.", saved.checkpoint)))
                }
                log.publish(r.agentId, r.sessionId, AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                mutate(saved.sessionId) { it.copy(lost = true, failure = "Execution recovery failed: ${e.message}") }
                KotlinLogging.logger("kinuvo.harness.execution").error { "Recovery failed for ${saved.agentId}/${saved.sessionId}: ${e.message}" }
            }
        }
    }

    private suspend fun save(record: ExecutionRecovery, entries: List<SessionEntry>? = null) = journal.withLock {
        if (entries == null) {
            recovery.save(record)
            lock.withLock { records[record.sessionId] = record }
        } else commitRecovery(record, entries)
    }
    /** Called under [journal]; observers only see entries after their recovery state commits. */
    private suspend fun commitRecovery(record: ExecutionRecovery, entries: List<SessionEntry>) {
        log.appendCommitted(record.agentId, record.sessionId, entries) { write ->
            recovery.commitRemote(record, write)
            lock.withLock { records[record.sessionId] = record }
        }
    }
    private suspend fun mutate(id: SessionId, commit: suspend (suspend () -> Unit) -> Unit = { it() }, change: (ExecutionRecovery) -> ExecutionRecovery): ExecutionRecovery = journal.withLock {
        val next = change(lock.withLock { records.getValue(id) })
        commit { recovery.save(next) }
        lock.withLock { records[id] = next }
        next
    }
    /** [mutate] only while [generation] is [id]'s current execution, so a revoked one can't restore its reference. */
    private suspend fun mutateIf(id: SessionId, generation: String, change: (ExecutionRecovery) -> ExecutionRecovery): ExecutionRecovery? = journal.withLock {
        val current = lock.withLock { records.getValue(id).takeIf { states[id]?.generation == generation } } ?: return@withLock null
        change(current).also { recovery.save(it); lock.withLock { records[id] = it } }
    }
    private val admissions = mutableMapOf<SessionId, Mutex>()
    /** Serializes run admission with native session restarts and cancellation retries. */
    private suspend fun admission(id: SessionId) = lock.withLock { admissions.getOrPut(id) { Mutex() } }
    /** The generation each Session's handoff prompt went to, until that native session shows it saw it. */
    private val handoffSent = mutableMapOf<SessionId, String>()
    private fun clearHandoffSent(id: SessionId, generation: String): Boolean = handoffSent[id] == generation && handoffSent.remove(id) != null
    suspend fun currentStateOwner(state: ExecutionState): String = lock.withLock {
        states.entries.firstOrNull { it.value === state }?.let { records.getValue(it.key).agentId }?.value
            ?: error("Stale execution generation")
    }
    suspend fun pendingRemoteRuns(id: SessionId) = lock.withLock { records[id]?.pendingRemoteRuns.orEmpty() }
    suspend fun owns(id: SessionId) = lock.withLock { id in records }
    suspend fun sessionAgent(id: SessionId) = lock.withLock { records.getValue(id).agentId }
    suspend fun inUse(connectionId: String) = lock.withLock { records.values.any { it.connection.id == connectionId && (it.sessionId in live || it.sessionId in opening) } }
    suspend fun agentInUse(agentId: AgentId) = lock.withLock { records.values.any { it.agentId == agentId && (it.sessionId in live || it.sessionId in opening) } }
    suspend fun record(id: SessionId) = lock.withLock { records.getValue(id) }
    /** Whether Session [id] is external and open to take a queued message now. */
    suspend fun deliverable(id: SessionId) = lock.withLock { records[id]?.let { !it.archived && !it.closed && !it.lost && it.failure == null } == true }
    suspend fun archives() = lock.withLock { records.values.filter { it.archived }.map { it.registration }.distinctBy { it.id } }
    /** [agentId]'s registration, including one archived in the catalog or kept only by its saved Sessions. */
    suspend fun registrationOrArchived(agentId: AgentId) =
        registry.registration(agentId) ?: registry.catalog().agents.firstOrNull { it.id == agentId && it.archived } ?: archives().firstOrNull { it.id == agentId }

    /** What an external Agent's [sessionId], or a new Session, can do while its connection has [readiness]. */
    suspend fun capabilities(agentId: AgentId, sessionId: SessionId?, readiness: ExecutionReadiness, server: ServerCapabilities, seq: Long): SessionCapabilities {
        val saved = sessionId?.let { session(agentId, it); record(it) }
        val registration = saved?.registration ?: registry.registration(agentId)
        val support = saved?.support ?: registration?.let { agent ->
            registry.catalog().connections.firstOrNull { it.config.id == agent.connectionId }?.capabilities
        }
        val tools = if (support?.mcp == true && registration != null) toolCatalog(registration.serverToolAgent(), sessionId) else emptyList()
        val availability = when {
            saved?.archived == true || readiness.reasonCode == "archived" -> CapabilityState.unavailable("Agent registration archived", "archived")
            saved?.failure != null -> CapabilityState.unavailable(saved.failure, "recovery_failed")
            saved?.closed == true -> CapabilityState.unavailable("Execution closed", "session_closed")
            saved?.lost == true -> CapabilityState.unavailable("Execution connection ended; saved history remains available", "session_lost")
            !readiness.online -> CapabilityState.unavailable(readiness.reason ?: "Check connection", readiness.reasonCode ?: "checking")
            else -> CapabilityState()
        }
        val config = saved?.connection ?: registration?.let { registry.configured(it.id) }
        val gates = config?.let { factory?.gates(it) } ?: HarnessGates.Unproven
        val offered = (saved?.support ?: support)?.copy(
            policyTolerances = if (gates.unproven.isEmpty()) Tolerance.ids.toSet() else emptySet(),
            options = support?.options.orEmpty().mapNotNull { option ->
                if (option.category != HarnessOptionCategory.MODE) option else {
                    val values = option.values.filter { value -> config != null && modeAllowed(value.id, factory?.gates(config, value.id) ?: HarnessGates.Unproven) }
                    option.copy(values = values).takeIf { values.isNotEmpty() }
                }
            },
        )
        return SessionCapabilities(seq, server, availability, tools = tools, queue = true,
            attachments = support?.supportedMimeTypes.orEmpty().associateWith { availability }, execution = offered)
    }

    suspend fun restore(agentId: AgentId) { lock.withLock { records.values.filter { it.agentId == agentId && it.archived } }.forEach { saved -> mutate(saved.sessionId) { it.copy(archived = false) } } }
    suspend fun archive(agentId: AgentId) { lock.withLock { records.values.filter { it.agentId == agentId } }.forEach { save(it.copy(archived = true)) } }
    suspend fun session(agentId: AgentId, id: SessionId): SessionInfo {
        val r = record(id); require(r.agentId == agentId)
        return log.session(agentId, id).copy(legacyOrder = r.legacyOrder)
    }
    suspend fun snapshot(id: SessionId): ExecutionSnapshot {
        val r = record(id)
        return log.executionSnapshot(r.agentId, id).copy(externalSessionId = r.externalSessionId).let { if (r.lost || r.closed) it.copy(phase = ExecutionPhase.Lost) else it }
    }
    override suspend fun snapshot(agentId: AgentId, sessionId: SessionId): ExecutionSnapshot { session(agentId, sessionId); return snapshot(sessionId) }
    override suspend fun create(agentId: AgentId): SessionInfo = create(agentId, null)

    internal suspend fun create(agentId: AgentId, child: SessionParent?, claim: (suspend (SessionInfo) -> Unit)? = null): SessionInfo {
        val config = registry.configured(agentId)
        val registration = requireNotNull(registry.registration(agentId))
        require(Regex("[a-z0-9][a-z0-9-]{0,31}").matches(agentId.value))
        val info = if (child == null) log.createSession(agentId, "", null, claim) else log.createChild(agentId, child)
        try {
            save(ExecutionRecovery(agentId, info.id, config, registration, Uuid.random().toString()))
            open(record(info.id))
            return session(agentId, info.id)
        } catch (e: Throwable) {
            if (child != null) withContext(NonCancellable) {
                // Creation holds the management lock. Remove ownership before SessionLog calls back into deletion.
                val turn = lock.withLock { records.remove(info.id); turns[info.id] }
                turn?.let { release(info.id, it) }
                runCatching { recovery.delete(agentId, info.id) }.onFailure { if (it !== e) e.addSuppressed(it) }
                runCatching { log.deleteChildIfPresent(agentId, info.id) }.onFailure { if (it !== e) e.addSuppressed(it) }
            }
            throw e
        }
    }
    context(_: Raise<SessionError>)
    suspend fun resume(id: SessionId): ExecutionSnapshot = admission(id).withLock {
        // Under admission a native session reset can't land between reading the record and opening from it.
        val old = record(id)
        if (!old.lost || old.closed || old.archived) raise(SessionError.CannotResume)
        // Without a native reference the harness starts a fresh session, told the history by a handoff.
        if (old.externalSessionId == null) mutate(id) { it.copy(handoff = it.handoff ?: "native_session_missing") }
        check(old.connection == registry.configured(old.agentId) && old.registration == registry.registration(old.agentId)) { "Execution configuration changed" }
        discard(id)
        if (old.pendingRemoteRuns.isEmpty()) sealInterrupted(id)
        log.appendAll(old.agentId, id, listOf(SessionEntry.Notice("gap:${Uuid.random()}", "history_gap", "The harness may restore context, but output produced while disconnected is unavailable.")))
        open(record(id).copy(generation = Uuid.random().toString(), lost = false, failure = null))
        snapshot(id)
    }
    private suspend fun admit(r: ExecutionRecovery, requested: SessionSettings? = null) {
        val settings = requested ?: log.storedSettings(r.agentId, r.sessionId)
        val mode = registry.catalog().connections.firstOrNull { it.config.id == r.connection.id }?.capabilities?.options
            ?.firstOrNull { it.category == HarnessOptionCategory.MODE }?.let { settings.harnessOptions[r.connection.id]?.get(it.id) ?: it.current }
        val declared = factory?.gates(r.connection, mode) ?: HarnessGates.Unproven
        val gates = if (mode != null && !modeAllowed(mode, declared)) HarnessGates.Unproven else declared
        val reason = if (gates.unproven.isNotEmpty()) "No proven Policy gate or verified disablement for: ${gates.unproven.joinToString()}." else
            policyAdmission(r.registration.serverToolAgent(), settings, gates)
        if (reason != null) {
            log.appendAll(r.agentId, r.sessionId, listOf(SessionEntry.Notice("policy:${Uuid.random()}", "policy_admission_refused", reason)))
            throw ExecutionRejected(reason)
        }
    }

    private suspend fun open(initial: ExecutionRecovery) {
        val id = initial.sessionId
        try { admit(initial) } catch (e: ExecutionRejected) {
            mutate(id) { it.copy(lost = true) }
            throw e
        }
        var r = initial
        var projection = LiveState(executionPhase = ExecutionPhase.Idle, entries = r.draft)
        var revision = 0L
        var draftFlush: Job? = null
        var written = TimeSource.Monotonic.markNow()
        suspend fun persist() { r = mutateIf(id, initial.generation) { r.copy(submissions = it.submissions, acceptedSubmissions = it.acceptedSubmissions, inputCheckpoint = it.inputCheckpoint, reportCheckpoint = it.reportCheckpoint, admission = it.admission, remoteCursor = it.remoteCursor, archived = it.archived, closed = it.closed, handoff = it.handoff) } ?: r; written = TimeSource.Monotonic.markNow() }
        // The native session saw the prompt carrying a handoff: never send it again, even after a drop and resume.
        suspend fun handoffSeen() { if (lock.withLock { clearHandoffSent(id, initial.generation) }) r = mutateIf(id, initial.generation) { it.copy(handoff = null) } ?: r }
        val sink = object : ExecutionSink {
            override suspend fun publish(event: AgentEvent) {
                if (event !is AgentEvent.ExecutionPhaseChanged) handoffSeen()
                revision++
                projection = projection.on(event)
                // Remote's cursor already checkpointed this output; publishing its delta must not apply it twice.
                if (r.remoteCursor != null) projection = projection.copy(entries = r.draft)
                r = r.copy(draft = projection.entries, lost = projection.executionPhase == ExecutionPhase.Lost)
                if (r.remoteCursor != null) {
                    if (event is AgentEvent.ExecutionPhaseChanged) { draftFlush?.cancel(); persist() }
                } else if (event !is AgentEvent.TextMessageContent && event !is AgentEvent.ThinkingContent && event !is AgentEvent.ExecutionEntryChanged || written.elapsedNow().inWholeMilliseconds >= 250) {
                    draftFlush?.cancel(); persist()
                } else if (draftFlush?.isActive != true) draftFlush = scope.launch {
                    delay(250)
                    val observed = revision
                    val draft = projection.entries
                    mutate(id) { current ->
                        if (current.generation == initial.generation && revision == observed && current.checkpoint.isEmpty()) current.copy(draft = draft) else current
                    }
                }
                val terminal = event is AgentEvent.ExecutionPhaseChanged && event.phase in setOf(ExecutionPhase.Idle, ExecutionPhase.Lost)
                // Harness turn ids stay internal; clients follow the Server's admitted run.
                val admitted = lock.withLock { turns[id]?.takeIf { it.generation == initial.generation }?.runId }?.let(::RunId)
                val output = when {
                    admitted == null -> event
                    event is AgentEvent.RunStarted -> event.copy(runId = admitted)
                    event is AgentEvent.RunFinished -> event.copy(runId = admitted)
                    event is AgentEvent.RunError -> event.copy(runId = admitted)
                    else -> event
                }
                if (!terminal) log.publish(r.agentId, id, output)
                if (event is AgentEvent.ExecutionPhaseChanged) {
                    if (event.phase == ExecutionPhase.Running || event.phase == ExecutionPhase.RequiresAction) {
                        lock.withLock {
                            if (states[id]?.generation == initial.generation)
                                if (turns[id] == null) turns[id] = Turn(initial.generation) { r.externalSessionId }.also { it.submitted.complete(true) }
                        }
                    }
                    if (event.phase == ExecutionPhase.Idle || event.phase == ExecutionPhase.Lost)
                        finish(r.agentId, id, initial.generation, { r.externalSessionId }, event.phase == ExecutionPhase.Lost, event)
                    if (event.phase == ExecutionPhase.Lost) scope.launch { releaseLost(id, initial.generation); readinessChanged() }
                }
            }
            override suspend fun commit(entries: List<SessionEntry>) {
                handoffSeen()
                revision++; draftFlush?.cancel()
                journal.withLock {
                    val current = lock.withLock {
                        check(states[id]?.generation == initial.generation) { "Stale execution generation" }
                        records.getValue(id)
                    }
                    suspend fun commit(output: List<SessionEntry>) {
                        var reduced = projection
                        output.forEach { reduced = reduced.on(it) }
                        val next = current.copy(checkpoint = emptyList(), draft = reduced.entries)
                        commitRecovery(next, output)
                        projection = reduced
                        r = next
                    }
                    try { commit(entries) }
                    catch (e: SessionCommitConflict) {
                        commit(listOf(SessionEntry.Notice("conflict:${r.generation}", "commit_conflict", "Execution output conflicts with saved history.", entries)))
                        throw e
                    }
                }
            }
        }
        val runStore = object : RunStore {
            override suspend fun append(runId: RunId, entries: List<SessionEntry>) { sink.commit(entries) }
            override suspend fun remoteCursor() = record(id).remoteCursor
            override suspend fun commitRemote(commits: List<RemoteCommit>, cursor: RemoteCursor) = journal.withLock {
                val current = lock.withLock {
                    check(states[id]?.generation == initial.generation) { "Stale execution generation" }
                    records.getValue(id)
                }
                check(current.remoteCursor?.sessionId?.let { it == cursor.sessionId } != false) { "Remote Session changed" }
                revision++; draftFlush?.cancel()
                var reduced = projection.copy(entries = cursor.draft)
                commits.flatMap { it.entries }.forEach { reduced = reduced.on(it) }
                val next = current.copy(remoteCursor = cursor, draft = reduced.entries)
                log.appendCommitted(current.agentId, id, commits.flatMap { it.entries }) { write -> recovery.commitRemote(next, write) }
                lock.withLock {
                    records[id] = next
                    val ended = commits.flatMap { it.entries }.filterIsInstance<SessionEntry.RunEnded>().map { it.runId }
                    turns[id]?.takeIf { it.generation == initial.generation && it.runId in ended }?.sealed = true
                }
                projection = reduced
                r = next
            }
        }
        val state = ExecutionState(id, { snapshot ->
            r = mutateIf(id, initial.generation) { it.copy(externalSessionId = snapshot.externalSessionId, lost = snapshot.phase == ExecutionPhase.Lost) } ?: r
            if (snapshot.phase == ExecutionPhase.RequiresAction) log.publish(r.agentId, id, AgentEvent.ExecutionPhaseChanged(snapshot.phase))
        }, ExecutionSnapshot(id, externalSessionId = r.externalSessionId), r.generation, sink, runStore, policyCeiling = { policyCeiling(r.registration.serverToolAgent(), log.storedSettings(r.agentId, id)) })
        val broker = ExecutionBroker(state)
        lock.withLock { states[id] = state; brokers[id] = broker; opening.add(id) }
        try {
            persist()
            log.publish(r.agentId, id, AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
            val session = withTimeout(30_000) { requireNotNull(factory).open(r.connection, r.registration, state, broker, scope) }
            val retained = lock.withLock {
                if (states[id] === state) { live[id] = session; true } else false
            }
            if (!retained) { session.close(); error("Execution connection ended during startup") }
            check(state.snapshot().phase != ExecutionPhase.Lost) { "Execution connection ended during startup" }
            r = r.copy(support = session.capabilities); persist()
            registry.negotiated(r.connection.id, session.capabilities)
            readinessChanged()
        } catch (e: Throwable) {
            runCatching { discard(id, initial.generation) }.onFailure { if (it !== e) e.addSuppressed(it) }
            throw e
        }
        finally { withContext(NonCancellable) { lock.withLock { if (states[id] == null || states[id] === state) opening.remove(id) } } }
    }
    override suspend fun send(params: SendParams): SendResult = send(params, null)

    internal suspend fun send(
        p: SendParams,
        report: SessionEntry.ToolReport?,
        kind: Runs.Kind = if (report != null) Runs.Kind.Wake else Runs.Kind.User,
        onRejected: suspend (ExecutionRejected) -> Unit = {},
        onStopped: suspend () -> Unit = {},
        commit: suspend (SendResult, suspend () -> Unit) -> Unit = { _, write -> write() },
    ): SendResult {
        require(p.delivery == SendDelivery.Turn) { "This external harness does not support Queue or Steer" }
        require(p.text.isNotBlank() || p.attachments.isNotEmpty())
        require(p.attachments.size <= MAX_ATTACHMENTS && p.attachments.distinct().size == p.attachments.size)
        val attachments = p.attachments.map(resolve)
        require(attachments.sumOf { it.attachment.size } <= MAX_ATTACHMENT_TOTAL_BYTES)
        val submission = p.submissionId ?: Uuid.random().toString()
        val retry = lock.withLock { records.values.firstOrNull { it.agentId == p.agentId && submission in it.submissions }?.sessionId }
        val id = p.sessionId ?: retry ?: create(p.agentId).id
        session(p.agentId, id)
        val saved = record(id)
        if (submission in saved.submissions) {
            val prior = log.entries(p.agentId, id).filterIsInstance<SessionEntry.UserMessage>().firstOrNull { it.submissionId == submission }
            require(prior == null || prior.copy(writtenAt = null) == SessionEntry.UserMessage(p.text, attachments = attachments.map { it.attachment }, voice = p.voice, submissionId = submission, action = p.action)) { "Submission identity reused with different content" }
            return SendResult(id, RunId(submission), p.text)
        }
        lock.withLock { turns[id]?.takeIf { it.finishing } }?.done?.await()
        lateinit var turn: Turn
        // TODO(PR5): a wake holds the management lock while it waits here, up to a reset's length.
        val (session, state, r) = admission(id).withLock {
            val r = record(id)
            check(r.connection == registry.configured(r.agentId) && r.registration == registry.registration(r.agentId)) { "Execution configuration changed" }
            admit(r)
            check(!r.archived && !r.closed && !r.lost && r.failure == null)
            attachments.forEach { require(it.attachment.mimeType in r.support.supportedMimeTypes) { "Unsupported attachment type" } }
            lock.withLock {
                if (id in turns) throw Runs.Busy()
                Triple(requireNotNull(live[id]), states.getValue(id), r).also { turn = Turn(it.second.generation) { it.second.snapshot().externalSessionId }; turns[id] = turn }
            }
        }
        var began = false
        try {
            observers.started(p.agentId, id, kind)
            state.begin()
            began = true
            state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running))
            val input = report ?: SessionEntry.UserMessage(p.text, attachments = attachments.map { it.attachment }, voice = p.voice, submissionId = submission, action = p.action)
            val handoff = if (r.handoff != null) buildContextHandoff(log.entries(p.agentId, id).withIndex().toList(), handoffBudget(currentInput = tokens(p.text)), freshSession = true) else null
            // A native session opened by this prompt has no reference yet, so RunEnded's nativeRef may differ from this one.
            // Each attempt is its own run, so a submission delivered again after a crash is sealed again if it is cut short.
            val runId = submission
            // Once admitted, the run goes on whatever happens to the caller; it is cancelled only through stop().
            withContext(NonCancellable) {
                lock.withLock { turn.runId = runId }
                val batch = listOf(SessionEntry.RunStarted(runId, kind.name.lowercase(), r.connection.id, nativeRef = r.externalSessionId), input)
                mutate(id, commit = { write -> commit(SendResult(id, RunId(submission), p.text), write) }) { current -> current.copy(submissions = current.submissions + (submission to null), admission = batch) }
                log.appendAll(p.agentId, id, batch)
                mutate(id) { it.copy(admission = emptyList()) }
                handoff?.takeIf { it.text.isNotEmpty() }?.let { h -> log.appendAll(p.agentId, id, listOf(SessionEntry.ContextHandoff("handoff:$submission", r.connection.id, r.connection.name,
                    resumed = false, itemCount = h.selected.size, fromSeq = h.selected.minOrNull(), toSeq = h.selected.maxOrNull(), omittedCount = h.omitted.size, fallbackReason = r.handoff))) }
                if (lock.withLock { turn.cancelled }) {
                    turn.submitted.complete(false)
                    try {
                        if (report != null) mutate(id) { it.copy(submissions = it.submissions - submission) }
                    } finally {
                        state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                    }
                    if (report != null) onStopped()
                    return@withContext
                }
                val job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        val options = clampModes(r.registration.serverToolAgent(), log.storedSettings(p.agentId, id)).harnessOptions[r.connection.id].orEmpty()
                        val text = listOfNotNull(handoff?.text?.ifEmpty { null }, liveVoiceInstructions.takeIf { p.voice }, p.text).joinToString("\n\n")
                        if (handoff != null) lock.withLock { handoffSent[id] = state.generation }
                        val accepted = session.prompt(ExecutionInput(text, attachments, p.action, runId = RunId(runId), submissionId = submission, admitted = true, options = options))
                        if (handoff != null) lock.withLock { clearHandoffSent(id, state.generation) }
                        // A Stop that came before the harness had this prompt was lost to it, so it is repeated now.
                        admission(id).withLock {
                            if (lock.withLock { turn.cancelled && !turn.finishing && turns[id] === turn }) session.cancel()
                        }
                        if (lock.withLock { states[id] === state }) mutate(id) { current -> current.copy(submissions = current.submissions + (submission to accepted.messageId), acceptedSubmissions = current.acceptedSubmissions + submission,
                            handoff = if (handoff != null) null else current.handoff) }
                    } catch (e: Exception) {
                        withContext(NonCancellable) {
                            lock.withLock { clearHandoffSent(id, state.generation) }
                            val rejected = e is ExecutionRejected && report != null
                            val broker = lock.withLock {
                                brokers[id]?.takeIf { states[id] === state && turns[id] === turn && !turn.finishing }
                                    ?.also { turn.rejected = rejected }
                            } ?: return@withContext
                            if (rejected) {
                                mutate(id) { it.copy(submissions = it.submissions - submission) }
                                onRejected(e)
                                try { state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle)) }
                                catch (_: IllegalStateException) { /* Execution was lost or replaced meanwhile. */ }
                            } else broker.lost()
                        }
                    }
                }
                lock.withLock { if (states[id] === state && turns[id] === turn) dispatch[id] = job }
                turn.submitted.complete(true)
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                val runId = lock.withLock { turn.runId.takeUnless { turn.finishing || turn.sealed }?.also { turn.sealed = true } }
                // Only a run whose RunStarted was written gets its end.
                if (runId == null && began) runCatching { state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle)) }
                if (runId != null) runCatching { log.endInterruptedRuns(p.agentId, id, runId = runId, nativeRef = r.externalSessionId, outcome = RunEndOutcome.Failed(e.message ?: "Send failed")) }
                    .onFailure { logger.warn { "run.end.unsaved session=${id.value} run=$runId: ${it.message}" } }
                // A turn that reached finish() is released by it, after its terminal event.
                if (!lock.withLock { turn.finishing }) release(id, turn)
            }
            throw e
        }
        return SendResult(id, RunId(submission), p.text)
    }

    override suspend fun stop(sessionId: SessionId) {
        val (session, turn) = lock.withLock {
            val turn = turns[sessionId]
            if (turn?.finishing == true) return
            turn?.cancelled = true
            live[sessionId] to turn
        }
        if (turn == null || turn.submitted.await()) session?.cancel()
    }
    /**
     * [settings] with each saved harness mode no looser than the Session's Risk tolerance under [agent]. Refused while
     * [sessionId] runs when that drops its harness's mode, since the drop restarts the native session.
     */
    suspend fun clampModes(agent: Agent, settings: SessionSettings, sessionId: SessionId? = null): SessionSettings {
        if (sessionId != null && owns(sessionId)) admit(record(sessionId), settings)
        if (settings.harnessOptions.isEmpty()) return settings
        val catalog = registry.catalog().connections.associateBy { it.config.id }
        val clamped = settings.copy(harnessOptions = settings.harnessOptions.mapValues { (id, chosen) ->
            catalog[id]?.let { clampModes(it.capabilities.options, chosen) { mode -> factory?.gates(it.config, mode) ?: HarnessGates.Unproven } } ?: chosen
        })
        check(sessionId == null || !isActive(sessionId) || !dropsMode(sessionId, settings, clamped)) { "Stop the run before lowering the Risk tolerance: it restarts the harness session" }
        return clamped
    }

    /** Whether [new] no longer sets a mode [old] set for [id]'s connection, so its native session can't be told to reset it. */
    private suspend fun dropsMode(id: SessionId, old: SessionSettings, new: SessionSettings): Boolean {
        if (!owns(id)) return false
        val connection = record(id).connection.id
        val modes = registry.catalog().connections.firstOrNull { it.config.id == connection }?.capabilities?.options.orEmpty()
            .filter { it.category == HarnessOptionCategory.MODE }.map { it.id }.ifEmpty { listOf(HarnessOptionCategory.MODE) }
        val after = new.harnessOptions[connection].orEmpty()
        return old.harnessOptions[connection].orEmpty().keys.any { it in modes && it !in after }
    }

    /**
     * Saves settings with [commit]. When they drop the mode of [id]'s harness, which its native session can't be told to
     * reset, that native session is replaced: its reference is forgotten durably before the settings are saved, so no
     * crash, resume or late write reopens it, then the old execution (open or opening) is closed and, if it was one, a
     * fresh native session opens. Its next prompt carries a context handoff. Refused while a run is active.
     */
    suspend fun commitSettings(id: SessionId, old: SessionSettings, new: SessionSettings, commit: suspend () -> Unit) {
        if (!dropsMode(id, old, new)) return commit()
        withContext(NonCancellable) { admission(id).withLock {
            check(!isActive(id)) { "Stop the run before lowering the Risk tolerance: it restarts the harness session" }
            var unsaved: Exception? = null
            val (taken, wasOpen) = journal.withLock {
                val revoked = lock.withLock { val open = id in live || id in opening; take(id) to open }
                val next = lock.withLock { records.getValue(id) }.copy(externalSessionId = null, handoff = "mode_reset")
                try { recovery.save(next); lock.withLock { records[id] = next } }
                catch (e: Exception) { unsaved = e; lock.withLock { records[id] = records.getValue(id).copy(lost = true) } }
                revoked
            }
            // Without the durable intent the old reference is still reusable, so the settings change is refused.
            unsaved?.let { close(taken); readinessChanged(); throw it }
            try { commit() } finally { close(taken); mutate(id) { it.copy(lost = true) } }
            val r = record(id)
            if (r.closed) return@withLock
            val opened = wasOpen && try { open(r.copy(generation = Uuid.random().toString(), lost = false, failure = null)); true }
                catch (e: Exception) { logger.warn { "native.restart.failed session=${id.value}: ${e.message}" }; readinessChanged(); false }
            val why = "because its mode could no longer be reset after the Risk tolerance changed; it gets a summary of earlier messages."
            log.appendAll(r.agentId, id, listOf(SessionEntry.Notice("restarted:${Uuid.random()}", "harness_session_restarted",
                if (opened) "Started a new ${r.connection.name} session $why" else "Will start a new ${r.connection.name} session when this Session resumes, $why")))
        } }
    }

    /** Applies the options for [id]'s connection that changed from [old] to [new] to its open harness session. */
    suspend fun applyOptions(id: SessionId, old: SessionSettings, new: SessionSettings) {
        if (!owns(id)) return
        if (dropsMode(id, old, new)) return
        val connection = record(id).connection.id
        val before = old.harnessOptions[connection].orEmpty()
        new.harnessOptions[connection].orEmpty().filter { (option, value) -> before[option] != value }.forEach { (option, value) ->
            runCatching { setOption(id, option, value) }.onFailure { logger.warn { "option.unapplied session=${id.value} $option=$value: ${it.message}" } }
        }
    }

    fun requireMode(config: HarnessConnection, value: String) {
        require(modeAllowed(value, factory?.gates(config, value) ?: HarnessGates.Unproven)) { "Mode '$value' does not preserve Policy gates" }
    }

    /** Applies a harness option to [id]'s open harness session; false when none is open or it can't take options. */
    suspend fun setOption(id: SessionId, optionId: String, value: String): Boolean = lock.withLock { live[id] }?.setOption(optionId, value) ?: false
    suspend fun closeExecution(id: SessionId) = admission(id).withLock {
        discard(id)
        sealInterrupted(id, closing = true)
        readinessChanged()
    }
    private fun interrupted(r: ExecutionRecovery) = SessionEntry.Notice("interrupted:${r.generation}", "execution_interrupted", "Execution ended before this output could be confirmed.", r.draft)

    private suspend fun sealInterrupted(id: SessionId, closing: Boolean = false) = journal.withLock {
        val r = record(id)
        val entries = if (r.draft.isNotEmpty()) listOf(interrupted(r)) else emptyList()
        val terminals = if (closing) log.interruptedRuns(r.agentId, id) else emptyList()
        commitRecovery(r.copy(draft = emptyList(), remoteCursor = if (closing) null else r.remoteCursor,
            closed = r.closed || closing, lost = r.lost || closing), entries + terminals)
    }
    private class Taken(val id: SessionId, val broker: ExecutionBroker?, val session: ExecutionSession?, val job: Job?, val turn: Turn?)
    /** Revokes [id]'s execution under [lock]: an open still in flight then finds itself replaced and closes. */
    private fun take(id: SessionId): Taken { states.remove(id); return Taken(id, brokers.remove(id), live.remove(id), dispatch.remove(id), turns[id]) }
    private suspend fun close(taken: Taken) {
        try { taken.broker?.lost() } finally {
            taken.job?.cancel()
            taken.session?.close()
        }
        // The old turn's terminal Lost lands before anything replaces it; one that never does is released.
        taken.turn?.let { turn -> withTimeoutOrNull(drainTimeout) { turn.done.await() } ?: sealAbandoned(taken.id, turn) }
    }
    /** Releases a turn whose finish never came, sealing its run as interrupted unless its finish already did. */
    private suspend fun sealAbandoned(id: SessionId, turn: Turn) {
        val (runId, publish) = lock.withLock {
            turn.runId?.takeIf { !turn.sealed }?.also { turn.sealed = true } to !turn.published.also { turn.published = true }
        }
        val agent = if (owns(id)) record(id).agentId else null
        if (runId != null && agent != null) runCatching { log.endInterruptedRuns(agent, id, runId = runId, nativeRef = turn.nativeRef(), excludeRuns = pendingRemoteRuns(id)) }
            .onFailure { logger.warn { "run.end.unsaved session=${id.value} run=$runId: ${it.message}" } }
        // A finish that claimed publishing is past its observers and only publishes then releases, so wait for it rather than
        // let a replacement start before its terminal lands. Otherwise this Lost is the turn's last word.
        if (!publish) { turn.done.await(); return }
        try { if (agent != null) log.publish(agent, id, AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost)) } finally { release(id, turn) }
    }
    /** Closes [id]'s execution, only if it is still [generation] when given, and marks it lost. */
    suspend fun discard(id: SessionId, generation: String? = null) = withContext(NonCancellable) {
        val taken = lock.withLock {
            if (generation != null && states[id]?.generation != generation) return@withContext
            take(id)
        }
        close(taken)
        if (owns(id)) mutate(id) { it.copy(lost = true) }
    }
    private suspend fun releaseLost(id: SessionId, generation: String) {
        val pair = lock.withLock {
            if (states[id]?.generation != generation) return
            states.remove(id); brokers.remove(id); live.remove(id) to dispatch.remove(id)
        }
        pair.second?.cancel()
        pair.first?.close()
    }
    suspend fun delete(agentId: AgentId, id: SessionId) {
        if (!owns(id)) return
        admission(id).withLock {
            require(record(id).agentId == agentId)
            discard(id)
            join(id)
            recovery.delete(agentId, id)
            lock.withLock { records.remove(id); handoffSent.remove(id); admissions.remove(id) }
        }
    }
    internal suspend fun validateAnswer(answer: RespondParams) {
        lock.withLock { brokers[answer.sessionId] }?.validate(answer.requestId, answer.answer.toHarnessJson())
    }

    override suspend fun answer(answer: RespondParams): Boolean = lock.withLock { live[answer.sessionId] }?.respond(answer.requestId, answer.answer)
        ?: (lock.withLock { brokers[answer.sessionId] }?.answer(answer.requestId, answer.answer.toHarnessJson()) ?: false)
    suspend fun close() { lock.withLock { states.keys.toList() }.forEach { discard(it) } }
}
