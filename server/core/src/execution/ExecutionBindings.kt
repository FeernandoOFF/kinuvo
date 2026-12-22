package kinuvo.server.execution


import arrow.core.raise.Raise
import arrow.core.raise.context.either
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
import kotlin.concurrent.Volatile
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger("kinuvo.harness.execution")

fun AgentRegistration.serverToolAgent() = Agent(id, name, AgentConfig(workspace = listOfNotNull(cwd)))

@Serializable
data class ExternalSession(val agentId: AgentId, val connectionId: String, val snapshot: ExecutionSnapshot)

class ExecutionBindings(
    val registry: ExecutionRegistry,
    private val factory: ExecutionFactory?,
    private val log: SessionLog,
    private val recovery: ExecutionRecoveryStore,
    private val readinessChanged: suspend () -> Unit = {},
    private val toolCatalog: suspend (Agent, SessionId?) -> List<ResolvedTool> = { _, _ -> emptyList() },
    private val policyCeiling: suspend (Agent, SessionSettings) -> PolicyCeiling = { agent, _ -> PolicyCeiling(tolerance = agent.config.approvals) },
    private val policyAdmission: suspend (Agent, SessionSettings, HarnessGates) -> String? = { _, _, _ -> null },
) {
    private val lock = Mutex()
    private val journal = Mutex()
    /** Populated by [reload] before [recover] runs, e.g. at Server startup. */
    private val records = mutableMapOf<SessionId, ExecutionRecovery>()
    /** The Sessions with a binding, readable without suspending; changes only with [records]. */
    @Volatile private var bound: Set<SessionId> = emptySet()
    /** The runners that open and run these Sessions; set once by whoever builds both. */
    lateinit var runs: Runs

    @Volatile private var deliverable: Set<SessionId> = emptySet()
    @Volatile private var resumable: Set<SessionId> = emptySet()

    private fun trackBound() {
        bound = records.keys.toSet()
        deliverable = records.values.filter { !it.archived && !it.closed && !it.lost && it.failure == null }.mapTo(mutableSetOf()) { it.sessionId }
        resumable = records.values.filter { it.lost && !it.archived && !it.closed && it.failure == null }.mapTo(mutableSetOf()) { it.sessionId }
    }

    fun isBound(id: SessionId) = id in bound

    /** Whether Session [id] is external and open to take a queued message now, readable without suspending. */
    fun isDeliverable(id: SessionId) = id in deliverable

    /** Whether Session [id] is lost but may resume by itself when input waits for it; an archived, closed or failed one never does. */
    fun isResumable(id: SessionId) = id in resumable && id !in held

    /** Whether Session [id] is lost and a resume may be asked for, held or not. */
    fun isLost(id: SessionId) = id in resumable

    suspend fun reload() { val loaded = recovery.load(); lock.withLock { records.clear(); records.putAll(loaded.associateBy { it.sessionId }); trackBound() } }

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
            lock.withLock { records[record.sessionId] = record; trackBound() }
        } else commitRecovery(record, entries)
    }
    /** Called under [journal]; observers only see entries after their recovery state commits. */
    private suspend fun commitRecovery(record: ExecutionRecovery, entries: List<SessionEntry>) {
        log.appendCommitted(record.agentId, record.sessionId, entries) { write ->
            recovery.commitRemote(record, write)
            lock.withLock { records[record.sessionId] = record; trackBound() }
        }
    }
    private suspend fun mutate(id: SessionId, commit: suspend (suspend () -> Unit) -> Unit = { it() }, change: (ExecutionRecovery) -> ExecutionRecovery): ExecutionRecovery = journal.withLock {
        val next = change(lock.withLock { records.getValue(id) })
        commit { recovery.save(next) }
        lock.withLock { records[id] = next; trackBound() }
        next
    }
    /** [mutate] only while [generation] is [id]'s current execution, so a revoked one can't restore its reference. */
    private suspend fun mutateIf(id: SessionId, generation: String, change: (ExecutionRecovery) -> ExecutionRecovery): ExecutionRecovery? = journal.withLock {
        val current = lock.withLock { records.getValue(id) }.takeIf { runs.runnerUnlessDeleted(id)?.isOpen(generation) == true } ?: return@withLock null
        change(current).also { recovery.save(it); lock.withLock { records[id] = it; trackBound() } }
    }
    private val admissions = mutableMapOf<SessionId, Mutex>()
    /** Serializes run admission with native session restarts and cancellation retries. */
    internal suspend fun admission(id: SessionId) = lock.withLock { admissions.getOrPut(id) { Mutex() } }
    /** The generation each Session's handoff prompt went to, until that native session shows it saw it. */
    private val handoffSent = mutableMapOf<SessionId, String>()
    private fun clearHandoffSent(id: SessionId, generation: String): Boolean = handoffSent[id] == generation && handoffSent.remove(id) != null
    internal suspend fun markHandoffSent(id: SessionId, generation: String) { lock.withLock { handoffSent[id] = generation } }
    internal suspend fun unmarkHandoffSent(id: SessionId, generation: String) { lock.withLock { clearHandoffSent(id, generation) } }
    suspend fun currentStateOwner(state: ExecutionState): String = lock.withLock {
        records[state.sessionId]?.takeIf { it.generation == state.generation }?.agentId?.value ?: error("Stale execution generation")
    }
    suspend fun pendingRemoteRuns(id: SessionId) = lock.withLock { records[id]?.pendingRemoteRuns.orEmpty() }
    suspend fun owns(id: SessionId) = lock.withLock { id in records }
    suspend fun sessionAgent(id: SessionId) = lock.withLock { records.getValue(id).agentId }
    suspend fun inUse(connectionId: String) = lock.withLock { records.values.any { it.connection.id == connectionId && runs.runnerOrNull(it.sessionId)?.isOpen() == true } }
    suspend fun agentInUse(agentId: AgentId) = lock.withLock { records.values.any { it.agentId == agentId && runs.runnerOrNull(it.sessionId)?.isOpen() == true } }
    suspend fun record(id: SessionId) = lock.withLock { records.getValue(id) }
    /** The Session that already holds [agentId]'s [submission], e.g. a send retried after its Session was created. */
    suspend fun sessionOfSubmission(agentId: AgentId, submission: String) = lock.withLock { records.values.firstOrNull { it.agentId == agentId && submission in it.submissions }?.sessionId }
    /** Whether Session [id] is external and open to take a queued message now. */
    suspend fun deliverable(id: SessionId) = isDeliverable(id)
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
        return SessionCapabilities(seq, server, availability, tools = tools, queue = DeliveryCapabilities.External.queue, steer = DeliveryCapabilities.External.steer,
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
    suspend fun snapshot(agentId: AgentId, sessionId: SessionId): ExecutionSnapshot { session(agentId, sessionId); return snapshot(sessionId) }
    suspend fun create(agentId: AgentId): SessionInfo = create(agentId, null)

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
                lock.withLock { records.remove(info.id); trackBound() }
                runCatching { recovery.delete(agentId, info.id) }.onFailure { if (it !== e) e.addSuppressed(it) }
                runCatching { log.deleteChildIfPresent(agentId, info.id) }.onFailure { if (it !== e) e.addSuppressed(it) }
            }
            throw e
        }
    }
    context(_: Raise<SessionError>)
    suspend fun resume(id: SessionId, auto: Boolean = false): ExecutionSnapshot = admission(id).withLock {
        // Under admission a native session reset can't land between reading the record and opening from it.
        val old = record(id)
        if (!old.lost || old.closed || old.archived) raise(SessionError.CannotResume)
        if (!auto) held(id, false)
        // Without a native reference the harness starts a fresh session, told the history by a handoff.
        if (old.externalSessionId == null) mutate(id) { it.copy(handoff = it.handoff ?: "native_session_missing") }
        if (old.connection != registry.configured(old.agentId) || old.registration != registry.registration(old.agentId)) throw ConfigChanged()
        discard(id)
        if (old.pendingRemoteRuns.isEmpty()) sealInterrupted(id)
        open(record(id).copy(generation = Uuid.random().toString(), lost = false, failure = null), quiet = auto)
        log.appendAll(old.agentId, id, listOf(SessionEntry.Notice("gap:${Uuid.random()}", "history_gap", "The harness may restore context, but output produced while disconnected is unavailable.")))
        snapshot(id)
    }
    /** Resumes lost Session [id] for input that waits on it; a Session that was resumed meanwhile, or can't be, is left as it is. */
    internal suspend fun autoResume(id: SessionId) {
        try { either<SessionError, ExecutionSnapshot> { resume(id, auto = true) } }
        catch (e: ConfigChanged) { held(id, true); throw e }
        catch (e: ExecutionRejected) { held(id, true); throw e }
    }

    /** Resumes lost Session [id] for a user's send as an explicit resume would, so a held one tries again and a refusal reaches the user. */
    internal suspend fun resumeForSend(id: SessionId) {
        either<SessionError, ExecutionSnapshot> { resume(id) }
    }

    private class ConfigChanged : IllegalStateException("Execution configuration changed")

    /** Sessions whose auto-resume stopped, since the Agent's configuration moved or a Policy refused them, until a resume is asked for. */
    @Volatile private var held: Set<SessionId> = emptySet()
    private fun held(id: SessionId, hold: Boolean) { held = if (hold) held + id else held - id }
    private val refusals = mutableMapOf<SessionId, String>()

    internal suspend fun admit(r: ExecutionRecovery, requested: SessionSettings? = null, quiet: Boolean = false) {
        val settings = requested ?: log.storedSettings(r.agentId, r.sessionId)
        val mode = registry.catalog().connections.firstOrNull { it.config.id == r.connection.id }?.capabilities?.options
            ?.firstOrNull { it.category == HarnessOptionCategory.MODE }?.let { settings.harnessOptions[r.connection.id]?.get(it.id) ?: it.current }
        val declared = factory?.gates(r.connection, mode) ?: HarnessGates.Unproven
        val gates = if (mode != null && !modeAllowed(mode, declared)) HarnessGates.Unproven else declared
        val reason = if (gates.unproven.isNotEmpty()) "No proven Policy gate or verified disablement for: ${gates.unproven.joinToString()}." else
            policyAdmission(r.registration.serverToolAgent(), settings, gates)
        if (reason != null) {
            val repeated = lock.withLock { refusals.put(r.sessionId, reason) == reason }
            if (!quiet || !repeated) log.appendAll(r.agentId, r.sessionId, listOf(SessionEntry.Notice("policy:${Uuid.random()}", "policy_admission_refused", reason)))
            throw ExecutionRejected(reason)
        }
        lock.withLock { refusals.remove(r.sessionId) }
    }


    /** What the Session's runner opens [r]'s generation with: its reference and state saved as the harness reports them. */
    private fun target(r: ExecutionRecovery): ExternalBinding {
        val id = r.sessionId
        val generation = r.generation
        return ExternalBinding(r.connection, r.registration, generation, ExecutionSnapshot(id, externalSessionId = r.externalSessionId),
            changed = { snapshot ->
                val saved = mutateIf(id, generation) { it.copy(externalSessionId = if (snapshot.phase == ExecutionPhase.Lost) it.externalSessionId else snapshot.externalSessionId, lost = snapshot.phase == ExecutionPhase.Lost) }
                if (saved != null && snapshot.phase == ExecutionPhase.RequiresAction) log.publish(saved.agentId, id, AgentEvent.ExecutionPhaseChanged(snapshot.phase))
            },
            policyCeiling = { policyCeiling(r.registration.serverToolAgent(), log.storedSettings(r.agentId, id)) },
            lost = { readinessChanged() },
            seen = { if (lock.withLock { clearHandoffSent(id, generation) }) mutateIf(id, generation) { it.copy(handoff = null) } },
        )
    }

    private suspend fun open(initial: ExecutionRecovery, quiet: Boolean = false) {
        val id = initial.sessionId
        try { admit(initial, quiet = quiet) } catch (e: ExecutionRejected) {
            mutate(id) { it.copy(lost = true) }
            throw e
        }
        val runner = runs.runner(id)
        try {
            save(initial)
            log.publish(initial.agentId, id, AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
            val session = runner.open(target(initial))
            check(runner.state()?.phase != ExecutionPhase.Lost) { "Execution connection ended during startup" }
            check(runner.isOpen(initial.generation)) { "Execution connection ended during startup" }
            mutateIf(id, initial.generation) { it.copy(support = session.capabilities) }
            registry.negotiated(initial.connection.id, session.capabilities)
            readinessChanged()
        } catch (e: Throwable) {
            runCatching { discard(id, initial.generation) }.onFailure { if (it !== e) e.addSuppressed(it) }
            runCatching { mutate(id) { if (it.generation == initial.generation) it.copy(lost = true) else it } }.onFailure { if (it !== e) e.addSuppressed(it) }
            throw e
        }
    }

    /** Journals [batch], a run's start and input, with its [submission] before they are logged, so a crash in between replays them. */
    internal suspend fun admitting(id: SessionId, submission: String, batch: List<SessionEntry>, commit: suspend (suspend () -> Unit) -> Unit) {
        mutate(id, commit = commit) { current -> current.copy(submissions = current.submissions + (submission to null), admission = batch) }
    }

    internal suspend fun admitted(id: SessionId) { mutate(id) { it.copy(admission = emptyList()) } }

    internal suspend fun forget(id: SessionId, submission: String) { mutate(id) { it.copy(submissions = it.submissions - submission) } }

    /** The harness took [submission]'s prompt, so it is not uncertain any more; [handoff] says the prompt carried the Session's context handoff. */
    internal suspend fun accepted(id: SessionId, generation: String, submission: String, messageId: String?, handoff: Boolean) {
        lock.withLock { clearHandoffSent(id, generation) }
        if (runs.runnerUnlessDeleted(id)?.isOpen(generation) != true) return
        mutate(id) { current -> current.copy(submissions = current.submissions + (submission to messageId), acceptedSubmissions = current.acceptedSubmissions + submission,
            handoff = if (handoff) null else current.handoff) }
    }

    /** The Session's atomic Remote checkpoint: its entries and cursor are saved together, or not at all. */
    fun remotePort(id: SessionId): RemotePort? = if (!isBound(id)) null else RemotePort({ lock.withLock { records[id]?.remoteCursor } }) { commits, cursor ->
        journal.withLock {
            val current = lock.withLock { records.getValue(id) }
            check(current.remoteCursor?.sessionId?.let { it == cursor.sessionId } != false) { "Remote Session changed" }
            var reduced = LiveState(executionPhase = ExecutionPhase.Idle, entries = cursor.draft)
            commits.flatMap { it.entries }.forEach { reduced = reduced.on(it) }
            val next = current.copy(remoteCursor = cursor, draft = reduced.entries)
            log.appendCommitted(current.agentId, id, commits.flatMap { it.entries }) { write -> recovery.commitRemote(next, write) }
            lock.withLock { records[id] = next; trackBound() }
        }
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
        check(sessionId == null || !runs.isActive(sessionId) || !dropsMode(sessionId, settings, clamped)) { "Stop the run before lowering the Risk tolerance: it restarts the harness session" }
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
     * crash or resume reopens it, then the old execution is closed and, if it was open, a fresh native session opens.
     * Its next prompt carries a context handoff. Refused while a run is active.
     */
    suspend fun commitSettings(id: SessionId, old: SessionSettings, new: SessionSettings, commit: suspend () -> Unit) {
        if (!dropsMode(id, old, new)) return commit()
        withContext(NonCancellable) { admission(id).withLock {
            check(!runs.isActive(id)) { "Stop the run before lowering the Risk tolerance: it restarts the harness session" }
            val wasOpen = runs.runnerUnlessDeleted(id)?.isOpen() == true
            var unsaved: Exception? = null
            journal.withLock {
                val next = lock.withLock { records.getValue(id) }.copy(externalSessionId = null, handoff = "mode_reset")
                try { recovery.save(next); lock.withLock { records[id] = next; trackBound() } }
                catch (e: Exception) { unsaved = e; lock.withLock { records[id] = records.getValue(id).copy(lost = true); trackBound() } }
            }
            // Without the durable intent the old reference is still reusable, so the settings change is refused.
            unsaved?.let { runs.runnerUnlessDeleted(id)?.discard(); readinessChanged(); throw it }
            try { commit() } finally { runs.runnerUnlessDeleted(id)?.discard(); mutate(id) { it.copy(lost = true) } }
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
    suspend fun setOption(id: SessionId, optionId: String, value: String): Boolean = runs.runnerOrNull(id)?.opened?.setOption(optionId, value) ?: false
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
    /** Closes [id]'s execution, only if it is still [generation] when given, and marks it lost. */
    suspend fun discard(id: SessionId, generation: String? = null) = withContext(NonCancellable) {
        if (runs.runnerUnlessDeleted(id)?.discard(generation) != true) return@withContext
        if (owns(id)) mutate(id) { it.copy(lost = true) }
    }
    suspend fun delete(agentId: AgentId, id: SessionId) {
        if (!owns(id)) return
        admission(id).withLock {
            require(record(id).agentId == agentId)
            discard(id)
            runs.join(id)
            recovery.delete(agentId, id)
            try { factory?.sessionDeleted(id) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { logger.warn(e) { "Could not drop the harness's data for deleted Session ${id.value}" } }
            lock.withLock { records.remove(id); trackBound(); handoffSent.remove(id); admissions.remove(id) }
        }
    }
    internal suspend fun validateAnswer(answer: RespondParams) {
        runs.runnerOrNull(answer.sessionId)?.broker?.validate(answer.requestId, answer.answer.toHarnessJson())
    }

    /** Hands [answer] to its open harness session; false when none is open or it holds no such request. */
    suspend fun answer(answer: RespondParams): Boolean {
        val runner = runs.runnerOrNull(answer.sessionId)
        return runner?.opened?.respond(answer.requestId, answer.answer) ?: (runner?.broker?.answer(answer.requestId, answer.answer.toHarnessJson()) ?: false)
    }

    /** Loses every open execution, as the Server shuts down: its runs end as lost. */
    suspend fun close() { coroutineScope { lock.withLock { records.keys.toList() }.filter { runs.runnerUnlessDeleted(it)?.isOpen() == true }.forEach { launch { discard(it) } } } }
}
