package kinuvo.server

import kinuvo.server.store.Store
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.isRecord
import kinuvo.protocol.session.RunPosition
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.LiveState
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.routine.RoutineRef
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.protocol.session.HistoryRangePage
import kinuvo.protocol.session.HistoryRangeParams
import kinuvo.protocol.session.SessionError
import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.currentChild
import kinuvo.protocol.session.withWrittenAt
import kinuvo.protocol.session.SessionParent
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionOrder
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.session.SessionUpdate
import kinuvo.protocol.session.SubAgentState
import kinuvo.protocol.session.SessionSnapshot
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.AgUiOutput
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.agui.AgUiRunTranslator
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.approval.InteractionId
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.update
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger("kinuvo.sessions")

/**
 * Every Session as one ordered stream of [SessionUpdate]s: its entries (seq = position), the active run as AG-UI events
 * from its own [AgUiRunTranslator] (buffered from `RUN_STARTED` for catch-up) and the other changes as items, delivered
 * to the clients subscribed to it. Appends, live events and subscriptions share one lock, so a subscriber never
 * misses or repeats an update. Status changes go to every [onChange] listener. The lock isn't reentrant: code holding
 * it only calls the underlying [store] and the private helpers.
 *
 * Entries live in the Store's database and live state only in memory. Subscriptions still read the whole log;
 * fixed-cutoff recovery reads bounded ranges.
 */
@OptIn(ExperimentalAtomicApi::class)
class SessionLog(
    private val store: Store,
    /** How many bytes of history, and of the active run, a Snapshot carries; the rest follows as Entry and Run frames, so no frame nears the client's limit. */
    private val snapshotEntryBytes: Int = 4 * 1024 * 1024,
    private val database: KinuvoDatabase? = null,
    private val clock: () -> Long,
) : Store by store {
    /** Receives one client's updates; returns false when it can't keep up, which unsubscribes it everywhere. */
    fun interface Subscriber {
        fun offer(update: SessionUpdate): Boolean
        /** False while the client is in the background, so it doesn't count as watching. */
        val watching: Boolean get() = true
    }

    private val lock = Mutex()
    private val counts = HashMap<SessionId, Int>()
    private val live = HashMap<SessionId, LiveState>()
    private val translators = HashMap<SessionId, AgUiRunTranslator>()
    private val runEvents = HashMap<SessionId, MutableList<SessionChange.Run>>()
    private val runPositions = HashMap<SessionId, RunPosition>()
    private val owners = HashMap<SessionId, AgentId>()
    private val completions = HashMap<SessionId, AgentEvent>()
    private enum class RunReply { None, Chat, Routine, Report }
    /** Token usage of each metered run, from the Measurements saved while it runs. */
    private val metered = HashMap<SessionId, RunUsage?>()

    /** Starts adding up the Measurements saved in [sessionId], for its run's [SessionEntry.RunEnded]. */
    suspend fun meterRun(sessionId: SessionId) = lock.withLock { metered[sessionId] = null }

    /** What [sessionId]'s run used since [meterRun]; null when it saved no Measurement. */
    suspend fun meteredRun(sessionId: SessionId): RunUsage? = lock.withLock { metered.remove(sessionId) }

    /** The saved settings, without the execution metadata [session] adds. */
    suspend fun storedSettings(agentId: AgentId, sessionId: SessionId) = store.session(agentId, sessionId).settings
    private val runReplies = HashMap<SessionId, RunReply>()
    suspend fun completion(sessionId: SessionId): AgentEvent? = lock.withLock { completions[sessionId] }
    private val subscribers = HashMap<SessionId, MutableSet<Subscriber>>()
    private val viewing = HashMap<Subscriber, SessionId>()
    private val changeListeners = AtomicReference(emptySet<(SessionInfo) -> Unit>())
    private val eventListeners = AtomicReference(emptySet<(AgentId, SessionId, AgentEvent) -> Unit>())
    private val deleteListeners = AtomicReference(emptySet<(AgentId, SessionId) -> Unit>())

    /** [listener] must not block: it's called while holding the lock. Closing the result removes it. */
    fun onChange(listener: (SessionInfo) -> Unit): AutoCloseable {
        changeListeners.update { it + listener }
        return AutoCloseable { changeListeners.update { it - listener } }
    }

    /** Sees every deleted Session; [listener] must not block: it's called while holding the lock. Closing the result removes it. */
    fun onDeleted(listener: (AgentId, SessionId) -> Unit): AutoCloseable {
        deleteListeners.update { it + listener }
        return AutoCloseable { deleteListeners.update { it - listener } }
    }

    /** Sees every run event; [listener] must not block: it's called while holding the lock. */
    fun onEvent(listener: (AgentId, SessionId, AgentEvent) -> Unit) {
        eventListeners.update { it + listener }
    }

    /** Whether a client in the foreground is subscribed to [sessionId]. */
    suspend fun watched(sessionId: SessionId): Boolean = lock.withLock { subscribers[sessionId].orEmpty().any { it.watching } }

    /** Whether any client is watching [sessionId]. */
    suspend fun viewed(sessionId: SessionId): Boolean = lock.withLock { sessionId in viewing.values }

    suspend fun setViewing(client: Subscriber, sessionId: SessionId?) = lock.withLock {
        if (sessionId == null) viewing.remove(client) else viewing[client] = sessionId
        Unit
    }

    suspend fun pending(sessionId: SessionId): List<PendingInteraction> = lock.withLock { live[sessionId]?.pending.orEmpty() }

    /** The run's own interactions: [pending] without the ones its child Sessions are waiting on. */
    suspend fun open(sessionId: SessionId): List<PendingInteraction> = lock.withLock {
        live[sessionId]?.let { state ->
            state.pending.filterNot { p -> state.interactionChildren[p.id]?.let { child -> live[child]?.pending?.any { it.id == p.id } } == true }
        }.orEmpty()
    }

    /** Shows every client that [id]'s answer is recorded and waits for the rest of the run's interactions. */
    suspend fun staged(sessionId: SessionId, id: InteractionId) = lock.withLock {
        val agentId = owners[sessionId] ?: return@withLock
        if (live[sessionId]?.pending?.any { it.id == id } == true) publishLocked(agentId, sessionId, AgentEvent.InteractionStaged(id))
    }

    /** Shows every client that [id] needs an answer again after its staged one was not released. */
    suspend fun unstaged(sessionId: SessionId, id: InteractionId) = lock.withLock {
        val agentId = owners[sessionId] ?: return@withLock
        if (live[sessionId]?.staged?.contains(id) == true) publishLocked(agentId, sessionId, AgentEvent.InteractionUnstaged(id))
    }

    /** Stop was requested for [sessionId]: a run that waits for answers ends as Idle instead of opening a new run. */
    suspend fun stopping(sessionId: SessionId) = lock.withLock { translators[sessionId]?.stopping() }

    /** Changes whenever an interaction leaves a Session's pending list. */
    val interactionsChanged = MutableStateFlow(0L)

    /** Called after an interaction was resolved, outside the lock. */
    var onInteractionResolved: suspend (SessionId, InteractionId) -> Unit = { _, _ -> }

    suspend fun status(sessionId: SessionId): SessionStatus = lock.withLock { statusOf(sessionId) }

    var executionMetadata: suspend (SessionInfo) -> SessionInfo = { it }

    override suspend fun session(agentId: AgentId, sessionId: SessionId): SessionInfo = executionMetadata(store.session(agentId, sessionId).copy(status = status(sessionId)))

    /** [before] is the last Session ID of the previous page; [routineId] picks that Routine's Sessions instead of the chats. */
    suspend fun page(agentId: AgentId, before: String?, limit: Int, routineId: String? = null, favoritesOnly: Boolean = false): SessionPage {
        val sessions = lock.withLock { store.sessions(agentId).map { executionMetadata(it).copy(status = statusOf(it.id)) } }
            .sortedWith(SessionOrder)
        val all = sessions.filter { (if (routineId == null) it.inChats else !it.hidden && it.routine?.id == routineId) && (!favoritesOnly || it.favorite) }
        val from = before?.let { id -> all.indexOfFirst { it.id.value == id } + 1 } ?: 0
        val page = all.drop(from).take(limit)
        val firstChats = before == null && routineId == null && !favoritesOnly
        return SessionPage(page, from + page.size < all.size, if (firstChats) all.filter { it.favorite } else emptyList(),
            if (before == null) sessions.count { it.inChats && it.settled && !it.favorite } else 0)
    }

    override suspend fun createSession(agentId: AgentId, instructions: String, routine: RoutineRef?): SessionInfo =
        createSession(agentId, instructions, routine, null)

    internal suspend fun createSession(agentId: AgentId, instructions: String, routine: RoutineRef?, claim: (suspend (SessionInfo) -> Unit)?): SessionInfo {
        val info = if (claim == null) store.createSession(agentId, instructions, routine) else
            checkNotNull(database).transaction { store.createSession(agentId, instructions, routine).also { claim(it) } }
        lock.withLock { changed(info) }
        return info
    }

    suspend fun createChild(agentId: AgentId, parent: SessionParent, settings: SessionSettings? = null, hidden: Boolean = false): SessionInfo = lock.withLock {
        val info = store.createSession(agentId, "")
        if (settings != null) store.append(agentId, info.id, SessionEntry.Settings(settings))
        store.append(agentId, info.id, SessionEntry.Details(parent = parent, hidden = hidden))
        store.session(agentId, info.id).also { changed(it) }
    }

    var onDelete: suspend (AgentId, SessionId) -> Unit = { _, _ -> }
    private val deleting = mutableSetOf<SessionId>()

    override suspend fun deleteSession(agentId: AgentId, sessionId: SessionId) = delete(agentId, sessionId)
    internal suspend fun deleteChildIfPresent(agentId: AgentId, sessionId: SessionId) = delete(agentId, sessionId, ifPresent = true)

    private suspend fun delete(agent: AgentId, id: SessionId, ifPresent: Boolean = false) {
        lock.withLock {
            if (ifPresent && store.sessions(agent).none { it.id == id }) return
            store.entryCount(agent, id)
            if (!deleting.add(id)) return
        }
        try {
            onDelete(agent, id)
            val children = lock.withLock {
                val linkedOwners = store.entries(agent, id).filterIsInstance<SessionEntry.Notice>().mapNotNull { it.child?.agentId }
                val owners = (linkedOwners + store.agents().map { it.id }).distinct()
                owners.flatMap { store.sessions(it) }.filter { it.parent?.sessionId == id }
            }
            children.forEach { deleteChildIfPresent(it.agentId, it.id) }
            lock.withLock {
                store.deleteSession(agent, id)
                deleteListeners.load().forEach { it(agent, id) }
                counts -= id
                live -= id
                translators -= id
                runEvents -= id
                runPositions -= id
                owners -= id
                interactionsChanged.value++
                completions -= id
                runReplies -= id
                subscribers -= id
            }
        } finally {
            withContext(NonCancellable) { lock.withLock { deleting -= id } }
        }
    }

    /**
     * Discards the conversation from [size] on with one tombstone, so positions never repeat, except run and decision
     * records, Details and (with [keepSettings]) Settings, which stay where they are. Subscribers get a fresh snapshot,
     * since the entries they hold changed.
     */
    suspend fun truncate(agentId: AgentId, sessionId: SessionId, size: Int) = lock.withLock {
        truncate(agentId, sessionId, size, false)
    }

    suspend fun discardSilentRun(agentId: AgentId, sessionId: SessionId, size: Int) = lock.withLock {
        truncate(agentId, sessionId, size, true)
    }

    private suspend fun truncate(agentId: AgentId, sessionId: SessionId, size: Int, keepSettings: Boolean) {
        fun kept(e: SessionEntry) = e.isRecord || e is SessionEntry.Details || keepSettings && e is SessionEntry.Settings || e is SessionEntry.Discarded
        val entries = store.entries(agentId, sessionId)
        val dropped = entries.withIndex().filter { (index, entry) -> index >= size && !kept(entry) }.map { it.index }.toSet()
        if (dropped.isNotEmpty()) discarded(agentId, sessionId, dropped)
    }

    /** Discards only the entries at [positions], e.g. an admission that shutdown cut short; every other entry stays. */
    suspend fun discard(agentId: AgentId, sessionId: SessionId, positions: Set<Int>, commit: suspend (suspend () -> Unit) -> Unit = { it() }) = lock.withLock {
        val entries = store.entries(agentId, sessionId)
        val dropped = positions.filter { it in entries.indices && entries[it] !is SessionEntry.Discarded }.toSet()
        if (dropped.isNotEmpty()) discarded(agentId, sessionId, dropped, commit)
    }

    private suspend fun discarded(agentId: AgentId, sessionId: SessionId, positions: Set<Int>, commit: suspend (suspend () -> Unit) -> Unit = { it() }) {
        commit { store.tombstone(agentId, sessionId, positions, clock()) }
        val history = store.committedEntries(agentId, sessionId)
        counts[sessionId] = history.next
        subscribers[sessionId]?.toList()?.forEach { send(agentId, sessionId, history, null, RESYNC_LIMIT, it) }
        changed(store.session(agentId, sessionId).copy(status = statusOf(sessionId)))
    }

    suspend fun updateDetails(
        agentId: AgentId, sessionId: SessionId, title: String? = null, favorite: Boolean? = null,
        settled: Boolean? = null, seen: Boolean? = null,
    ): SessionInfo = updateDetails(agentId, sessionId) { previous ->
        previous.copy(
            title = if (title == null) previous.title else title.trim().take(MAX_SESSION_TITLE).ifEmpty { null },
            favorite = favorite ?: previous.favorite,
            settled = settled ?: previous.settled,
            unread = previous.unread && seen != true,
        )
    }

    internal suspend fun updateDetails(agentId: AgentId, sessionId: SessionId, edit: (SessionEntry.Details) -> SessionEntry.Details): SessionInfo = lock.withLock {
        val previous = store.sessionDetails(agentId, sessionId)
        val next = edit(previous)
        if (next != previous) saveDetails(agentId, sessionId, next)
        store.session(agentId, sessionId).copy(status = statusOf(sessionId)).also { if (next != previous) changed(it) }
    }

    private suspend fun saveDetails(agentId: AgentId, sessionId: SessionId, details: SessionEntry.Details) {
        val seq = count(agentId, sessionId)
        val next = details.copy(writtenAt = clock())
        store.append(agentId, sessionId, next)
        saved(agentId, sessionId, seq, next)
    }

    override suspend fun append(agentId: AgentId, sessionId: SessionId, entry: SessionEntry) = lock.withLock {
        val seq = count(agentId, sessionId)
        val stamped = entry.withWrittenAt(entry.writtenAt ?: clock())
        store.append(agentId, sessionId, stamped)
        saved(agentId, sessionId, seq, stamped)
        metadata(agentId, sessionId, listOf(stamped))
    }

    override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> =
        appendCommitted(agentId, sessionId, entries) { it() }

    internal suspend fun appendCommitted(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>, commit: suspend (suspend () -> Unit) -> Unit): List<SessionEntry> = lock.withLock {
        val seq = count(agentId, sessionId)
        var added = emptyList<SessionEntry>()
        commit { added = store.appendAll(agentId, sessionId, entries.map { it.withWrittenAt(it.writtenAt ?: clock()) }) }
        added.forEachIndexed { index, entry -> saved(agentId, sessionId, seq + index, entry) }
        metadata(agentId, sessionId, added)
        added
    }

    private suspend fun saved(agentId: AgentId, sessionId: SessionId, seq: Int, entry: SessionEntry) {
        counts[sessionId] = seq + 1
        if (entry is SessionEntry.Measurement && metered.containsKey(sessionId)) metered[sessionId] = (metered[sessionId] ?: RunUsage()).let {
            it.copy(inputTokens = it.inputTokens + (entry.metrics.inputTokens ?: 0), outputTokens = it.outputTokens + (entry.metrics.outputTokens ?: 0))
        }
        runReplies[sessionId]?.let { reply ->
            runReplies[sessionId] = when {
                entry is SessionEntry.UserMessage && entry.routine != null -> RunReply.Routine
                entry is SessionEntry.Outcome -> if (entry.report) RunReply.Report else RunReply.Routine
                entry is SessionEntry.AssistantMessage && entry.text.isNotBlank() && reply == RunReply.None -> RunReply.Chat
                else -> reply
            }
        }
        val visible = entry.forClient()
        live[sessionId]?.let {
            val state = it.on(visible)
            if (state.queued.isNotEmpty() || state.running || state.reflectionId != null || state.executionPhase != null || state.entries.isNotEmpty() || state.pending.isNotEmpty() || state.children.isNotEmpty())
                live[sessionId] = state else live.remove(sessionId)
        }
        deliver(SessionUpdate(agentId, sessionId, SessionChange.Entry(seq, visible, store.committedEntries(agentId, sessionId, seq, seq + 1).entries.single().runId)))
    }

    /** Persists [event]'s text as a [SessionEntry.Notice] so it gets a real seq, instead of only ever reaching a client that was subscribed at the instant it fired. */
    private suspend fun recordNotice(agentId: AgentId, sessionId: SessionId, code: String, message: String) {
        val seq = count(agentId, sessionId)
        val entry = SessionEntry.Notice(Uuid.random().toString(), code, message, writtenAt = clock())
        store.append(agentId, sessionId, entry)
        saved(agentId, sessionId, seq, entry)
    }

    private suspend fun metadata(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>) {
        if (entries.any { it is SessionEntry.UserMessage || it is SessionEntry.Settings || it is SessionEntry.Details })
            changed(store.session(agentId, sessionId).copy(status = statusOf(sessionId)))
    }

    /** Appends [entry] to [sessionId] for the Agent whose run last published there; false if none has since startup. */
    suspend fun appendToOwner(sessionId: SessionId, entry: SessionEntry): Boolean {
        val agentId = lock.withLock { owners[sessionId] } ?: return false
        append(agentId, sessionId, entry)
        return true
    }

    suspend fun publish(agentId: AgentId, sessionId: SessionId, update: AgentEvent) {
        lock.withLock { publishLocked(agentId, sessionId, update) }
        if (update is AgentEvent.InteractionResolved) onInteractionResolved(sessionId, update.id)
    }

    private suspend fun publishLocked(agentId: AgentId, sessionId: SessionId, update: AgentEvent) {
        owners[sessionId] = agentId
        val event = when (update) {
            is AgentEvent.SubAgentChanged -> update.copy(child = update.child.forClient())
            is AgentEvent.ExecutionEntryChanged -> update.copy(entry = update.entry.forClient())
            else -> update
        }
        store.entryCount(agentId, sessionId)
        when(event) {
            is AgentEvent.RunStarted -> completions.remove(sessionId)
            is AgentEvent.RunFinished, is AgentEvent.RunError -> completions[sessionId] = event
            is AgentEvent.ExecutionPhaseChanged -> if (event.phase == ExecutionPhase.Running && live[sessionId]?.executionPhase == ExecutionPhase.Idle) completions.remove(sessionId) else Unit
            else -> Unit
        }
        // A plain live event would only reach a subscriber watching at this exact moment, and render wherever the
        // client happens to append it; as an entry it gets a real seq, so it survives a reconnect and sits where it belongs.
        when (event) {
            is AgentEvent.RunError -> recordNotice(agentId, sessionId, "run_error", event.message)
            is AgentEvent.Warning -> recordNotice(agentId, sessionId, "warning", event.message)
            else -> Unit
        }
        val previous = live[sessionId] ?: LiveState()
        val state = previous.on(event)
        val started = event is AgentEvent.RunStarted || event is AgentEvent.ExecutionPhaseChanged &&
            event.phase == ExecutionPhase.Running && previous.executionPhase != ExecutionPhase.Running &&
            previous.executionPhase != ExecutionPhase.RequiresAction
        if (started) runReplies[sessionId] = RunReply.None
        val reply = when {
            event is AgentEvent.RunFinished || event is AgentEvent.RunError ||
                event is AgentEvent.ExecutionPhaseChanged && event.phase in setOf(ExecutionPhase.Idle, ExecutionPhase.Lost) ->
                runReplies.remove(sessionId)
            else -> null
        }
        val unread = event is AgentEvent.RunFinished && !event.cancelled && (reply == RunReply.Chat || reply == RunReply.Report) &&
            sessionId !in viewing.values
        val unsettle = started || state.status == SessionStatus.Waiting && previous.status != SessionStatus.Waiting
        val inboxChanged = if (unread || unsettle) {
            val details = store.sessionDetails(agentId, sessionId)
            val next = details.copy(settled = details.settled && !unsettle, unread = details.unread || unread)
            (next != details).also { if (it) saveDetails(agentId, sessionId, next) }
        } else false
        if (state.queued.isNotEmpty() || state.running || state.reflectionId != null || state.executionPhase != null || state.entries.isNotEmpty() || state.pending.isNotEmpty() || state.children.isNotEmpty())
                live[sessionId] = state else live.remove(sessionId)
        if (state.pending.size < previous.pending.size) interactionsChanged.value++
        wire(agentId, sessionId, event)
        eventListeners.load().forEach { it(agentId, sessionId, event) }
        if (inboxChanged || state.status != previous.status) changed(store.session(agentId, sessionId).copy(status = state.status))
    }

    /**
     * A run that ends by cancellation (stopped, backgrounded, or the host's background budget expired) publishes no
     * terminal event of its own, so nothing would otherwise clear a stale `running` flag or a pending Approval,
     * Questions or Connect it left behind. Call once the run's job has fully finished; a no-op if the run already
     * published its own terminal event (e.g. it answered its last interaction and replied before it was cancelled).
     */
    suspend fun clearIfStopped(agentId: AgentId, sessionId: SessionId) = lock.withLock {
        val previous = live[sessionId] ?: return@withLock
        val own = previous.pending.filter { it.id !in previous.interactionChildren }
        if (!previous.running && own.isEmpty()) return@withLock
        own.forEach { publishLocked(agentId, sessionId, AgentEvent.InteractionResolved(it.id)) }
        publishLocked(agentId, sessionId, AgentEvent.Idle)
    }

    /**
     * At startup no run can still be active, so a tool call a Session's run never answered (the process restarted
     * mid-turn, e.g. while waiting on an `mcp_login` sign-in) would otherwise stay unresolved forever: no result
     * means no further event ever arrives to tell a client it stopped running. [owned] names Sessions an external
     * harness already recovers on its own (its own draft/checkpoint bookkeeping handles those). Any run without its
     * [SessionEntry.RunEnded], on either path, ends as interrupted unless [deferredRuns] leaves it to a Remote cursor.
     */
    suspend fun recoverOrphanedToolCalls(deferredRuns: suspend (SessionId) -> Set<String> = { emptySet() }, owned: suspend (SessionId) -> Boolean) {
        for (agent in store.agents()) {
            for (info in store.sessions(agent.id)) {
                val entries = store.entries(agent.id, info.id)
                if (!owned(info.id)) {
                    val answered = entries.filterIsInstance<SessionEntry.ToolResult>().mapTo(mutableSetOf()) { it.id }
                    val orphaned = entries.filterIsInstance<SessionEntry.ToolCall>().filter { it.parent == null && it.id !in answered }
                    for (call in orphaned)
                        append(agent.id, info.id, SessionEntry.ToolResult(call.id, call.name, "The Server restarted before this tool call finished.", isError = true, identity = call.identity))
                }
                endInterruptedRuns(agent.id, info.id, entries, excludeRuns = deferredRuns(info.id))
            }
        }
    }

    /** Ends each run of [sessionId] without its [SessionEntry.RunEnded] as interrupted, e.g. at startup. */
    suspend fun endInterruptedRuns(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>? = null, runId: String? = null, nativeRef: String? = null,
        outcome: RunEndOutcome = RunEndOutcome.Failed("interrupted"), excludeRuns: Set<String> = emptySet()) {
        val unfinished = interruptedRuns(agentId, sessionId, entries, runId, nativeRef, outcome, excludeRuns)
        if (unfinished.isNotEmpty()) appendAll(agentId, sessionId, unfinished)
    }

    internal suspend fun interruptedRuns(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>? = null, runId: String? = null, nativeRef: String? = null,
        outcome: RunEndOutcome = RunEndOutcome.Failed("interrupted"), excludeRuns: Set<String> = emptySet()): List<SessionEntry.RunEnded> {
        val all = entries ?: store.entries(agentId, sessionId)
        val ended = all.filterIsInstance<SessionEntry.RunEnded>().mapTo(mutableSetOf()) { it.runId }
        return all.filterIsInstance<SessionEntry.RunStarted>().filter { it.runId !in ended && it.runId !in excludeRuns && (runId == null || it.runId == runId) }
            .map { SessionEntry.RunEnded(it.runId, outcome, nativeRef = nativeRef ?: it.nativeRef) }
    }

    /** Sends [subscriber] a [SessionSnapshot] with the entries from [after] on (or the last [limit]), then keeps it subscribed. */
    suspend fun subscribe(agentId: AgentId, sessionId: SessionId, after: Int?, limit: Int, subscriber: Subscriber, rewrite: Long? = null) = lock.withLock {
        val history = store.committedEntries(agentId, sessionId)
        counts[sessionId] = history.next
        subscribers.getOrPut(sessionId) { mutableSetOf() } += subscriber
        send(agentId, sessionId, history, after, limit, subscriber, rewrite)
    }

    /** The Snapshot and Continued frames that catch a client up from [after]; the lock must be held. */
    private fun catchUp(sessionId: SessionId, history: HistoryRangePage, after: Int?, limit: Int, rewrite: Long? = null): List<SessionChange> {
        val entries = history.entries.map { it.entry }
        val start = windowStart(entries, entries.size, limit)
        val latest = history.rewrite
        // A prefix the client holds that was rewritten since: a snapshot that can't continue it, so the client replaces it.
        val stale = after != null && rewrite != latest
        val from = when {
            stale -> if (start == after) maxOf(0, after - 1) else start
            after == null || after > entries.size || after < start -> start
            else -> after
        }
        if (after != null && from != after) logger.info { "session.resync session=${sessionId.value} after=$after entries=${entries.size} from=$from" }
        val children = entries.filterIsInstance<SessionEntry.Notice>().mapNotNull { it.currentChild?.forClient() }.associateBy { it.sessionId }
        val state = (live[sessionId] ?: LiveState()).let { it.copy(children = children + it.children) }.forSnapshot()
        val run = runEvents[sessionId].orEmpty().toList()
        val page = entries.drop(from).map { it.forClient() }
        var size = 0
        val inline = page.takeWhile { size += ProtocolJson.encodeToString(SessionEntry.serializer(), it).encodeToByteArray().size; size <= snapshotEntryBytes }
        var runSize = 0
        val inlineRun = run.takeWhile { runSize += ProtocolJson.encodeToString(SessionChange.Run.serializer(), it).encodeToByteArray().size; runSize <= snapshotEntryBytes }
        val snapshot = SessionSnapshot(from, entries.size, inline, state, inlineRun, latest, history.entries.drop(from).take(inline.size).map { it.runId })
        var next = from + inline.size
        return listOf<SessionChange>(SessionChange.Snapshot(snapshot)) +
            bounded(page.drop(inline.size)) { ProtocolJson.encodeToString(SessionEntry.serializer(), it) }
                .map { chunk -> SessionChange.Continued(next, entries = chunk, entryRunIds = history.entries.drop(next).take(chunk.size).map { it.runId }).also { next += chunk.size } } +
            bounded(run.drop(inlineRun.size)) { ProtocolJson.encodeToString(SessionChange.Run.serializer(), it) }.map { SessionChange.Continued(run = it) }
    }

    private fun <T> bounded(items: List<T>, encode: (T) -> String): List<List<T>> {
        val chunks = mutableListOf<MutableList<T>>()
        var used = 0
        for (item in items) {
            val size = encode(item).encodeToByteArray().size
            if (chunks.isEmpty() || used + size > snapshotEntryBytes) { chunks.add(mutableListOf()); used = 0 }
            chunks.last() += item
            used += size
        }
        return chunks
    }

    private fun send(agentId: AgentId, sessionId: SessionId, history: HistoryRangePage, after: Int?, limit: Int, subscriber: Subscriber, rewrite: Long? = null) {
        for (change in catchUp(sessionId, history, after, limit, rewrite))
            if (!subscriber.offer(SessionUpdate(agentId, sessionId, change))) return dropped(sessionId, subscriber)
    }

    /** What [subscribe] would send for the whole Session, read at one point in time and without subscribing anyone; relayed child interactions staged in their own Session count as staged. */
    suspend fun capture(agentId: AgentId, sessionId: SessionId): List<SessionChange> = lock.withLock {
        val own = live[sessionId]
        val relayed = own?.interactionChildren.orEmpty().filter { (id, child) -> live[child]?.staged?.contains(id) == true }.keys
        catchUp(sessionId, store.committedEntries(agentId, sessionId), null, Int.MAX_VALUE).map { change ->
            if (change is SessionChange.Snapshot && relayed.isNotEmpty())
                SessionChange.Snapshot(change.snapshot.copy(state = change.snapshot.state.copy(staged = change.snapshot.state.staged + relayed)))
            else change
        }
    }

    /** Hands [event] to the Session's translator and delivers what comes out, buffering the active run's events. */
    private fun wire(agentId: AgentId, sessionId: SessionId, event: AgentEvent) {
        val buffer = runEvents.getOrPut(sessionId) { mutableListOf() }
        for (output in translators.getOrPut(sessionId) { AgUiRunTranslator(sessionId) }.on(event)) when (output) {
            is AgUiOutput.Run -> {
                val emitted = output.event
                if (emitted is AgUiEvent.RunStarted) buffer.clear()
                val position = if (emitted is AgUiEvent.RunStarted) RunPosition(emitted.runId) else checkNotNull(runPositions[sessionId])
                val envelope = SessionChange.Run(emitted, position.runId, position.index + 1)
                runPositions[sessionId] = position.advance(envelope)
                buffer += envelope
                deliver(SessionUpdate(agentId, sessionId, envelope))
                if (emitted is AgUiEvent.RunFinished && emitted.outcome !is RunOutcome.Interrupted || emitted is AgUiEvent.RunError) buffer.clear()
            }
            is AgUiOutput.Item -> {
                val item = output.event
                if (item !is AgentEvent.ToolCallStart && item !is AgentEvent.ToolCallResult && item !is AgentEvent.TextMessageEnd && item !is AgentEvent.Compacted)
                    deliver(SessionUpdate(agentId, sessionId, SessionChange.Item(item)))
            }
        }
        if (event is AgentEvent.RunFinished || event is AgentEvent.RunError || event is AgentEvent.Idle ||
            event is AgentEvent.ExecutionPhaseChanged && event.phase in setOf(ExecutionPhase.Idle, ExecutionPhase.Lost)) buffer.clear()
    }

    suspend fun unsubscribe(sessionId: SessionId, subscriber: Subscriber) = lock.withLock {
        subscribers[sessionId]?.remove(subscriber)
        Unit
    }

    suspend fun unsubscribeAll(subscriber: Subscriber) = lock.withLock { removeEverywhere(subscriber) }

    /**
     * Entries before seq [before] holding up to [limit] a client shows. Read without the lock: a page read during a
     * [truncate] may still show entries it discards, and the resync snapshot that follows replaces them.
     */
    suspend fun history(agentId: AgentId, sessionId: SessionId, before: Int, limit: Int): List<SessionChange.Entry> {
        // Reads the whole file for one page; a DB fetches just the range.
        val entries = store.entries(agentId, sessionId)
        val to = before.coerceIn(0, entries.size)
        val from = windowStart(entries, to, limit)
        return store.committedEntries(agentId, sessionId, from, to).entries.map { it.copy(entry = it.entry.forClient()) }
    }

    context(_: Raise<SessionError>)
    suspend fun historyRange(params: HistoryRangeParams): HistoryRangePage = lock.withLock {
        ensure(params.after >= 0 && params.cutoff >= params.after && params.limit in 1..MAX_PAGE) { SessionError.Invalid("Invalid history range or page size") }
        val count = store.entryCount(params.agentId, params.sessionId)
        ensure(params.cutoff <= count) { SessionError.Conflict("History cutoff is no longer available; reset the Session") }
        val page = store.committedEntries(params.agentId, params.sessionId, params.after, params.cutoff, params.limit)
        ensure(page.rewrite == params.rewrite) { SessionError.Conflict("History was rewritten; reset the Session") }
        page.copy(entries = page.entries.map { it.copy(entry = it.entry.forClient()) })
    }

    private fun statusOf(sessionId: SessionId) = live[sessionId]?.status ?: SessionStatus.Idle

    private fun removeEverywhere(subscriber: Subscriber) {
        viewing.remove(subscriber)
        subscribers.values.forEach { it.remove(subscriber) }
    }

    private suspend fun count(agentId: AgentId, sessionId: SessionId): Int {
        return store.entryCount(agentId, sessionId).also { counts[sessionId] = it }
    }

    private fun deliver(update: SessionUpdate) {
        subscribers[update.sessionId]?.toList()?.forEach { if (!it.offer(update)) dropped(update.sessionId, it) }
    }

    private fun dropped(sessionId: SessionId, subscriber: Subscriber) {
        logger.warn { "session.subscriber.dropped session=${sessionId.value}: it couldn't keep up or has gone" }
        removeEverywhere(subscriber)
    }

    private fun changed(info: SessionInfo) = changeListeners.load().forEach { it(info) }

    private companion object {
        const val RESYNC_LIMIT = 100
    }
}

/** Whether chats show [this]; entries it leaves out (as the client renders them) don't count toward a window's limit. */
private val SessionEntry.shownInChat get() = !isRecord && when (this) {
    is SessionEntry.Notice -> child == null
    is SessionEntry.ReflectionReview -> !result?.proposals.isNullOrEmpty()
    is SessionEntry.Discarded, is SessionEntry.Context, is SessionEntry.Started, is SessionEntry.Settings, is SessionEntry.Details,
    is SessionEntry.Measurement, is SessionEntry.Outcome, is SessionEntry.ContextHandoff, is SessionEntry.Unknown -> false
    else -> true
}

/** How many entries, shown or not, a window may hold per entry it shows. */
private const val RAW_WINDOW = 4

/** Where a window ending at [end] starts so it holds [limit] entries a client shows, at most [RAW_WINDOW] × [limit] in all. */
private fun windowStart(entries: List<SessionEntry>, end: Int, limit: Int): Int {
    var shown = 0
    var i = end
    while (i > 0 && shown < limit && end - i < limit.toLong() * RAW_WINDOW) { i--; if (entries[i].shownInChat) shown++ }
    return i
}

internal fun SubAgentState.forClient() = if (private && !delivered && result != null) copy(result = null) else this

private fun SessionEntry.forClient(): SessionEntry = if (this is SessionEntry.Notice)
    copy(child = child?.forClient(), draft = draft.map { it.forClient() }) else this

internal const val MAX_SESSION_TITLE = 100
