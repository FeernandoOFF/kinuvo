package kinuvo.app.session

import kinuvo.protocol.surface.SurfaceAction
import kinuvo.app.connection.*
import kinuvo.client.ConnectionState
import kinuvo.client.KinuvoClient
import kinuvo.client.WatchedView
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.capability.ServerFeature
import kinuvo.protocol.capability.supports
import kinuvo.protocol.execution.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.session.*
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.skill.*
import kinuvo.protocol.surface.*
import kotlin.time.Clock
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import io.github.oshai.kotlinlogging.KotlinLogging

private val log = KotlinLogging.logger("kinuvo.sessions")

/**
 * One Session as held on this Device: a window of its entries starting at [firstSeq], what its Server reports besides
 * them in [live] and the active run's AG-UI items in [run]. [loaded] turns true once the first snapshot arrived.
 */
data class SessionData(
    val agentId: AgentId,
    val firstSeq: Int = 0,
    val entries: List<SessionEntry> = emptyList(),
    val live: LiveState = LiveState(),
    val run: AgUiRunState = AgUiRunState(),
    val loaded: Boolean = false,
    val loadingOlder: Boolean = false,
    val receivedAt: Map<String, Long> = emptyMap(),
    /** The Server's [SessionSnapshot.rewrite] these entries match. */
    val rewrite: Long? = null,
    val entryRunIds: List<String?> = emptyList(),
) {
    val children: Map<SessionId, SubAgentState> get() = entries.filterIsInstance<SessionEntry.Notice>().mapNotNull { it.currentChild }.associateBy { it.sessionId } + live.children
    val seen get() = firstSeq + entries.size
    val hasOlder get() = firstSeq > 0
    val items: List<ChatItem> by lazy { chatItems() }
}

/** The loaded pages of an Agent's Sessions, newest first. */
@Serializable
data class SessionList(
    val sessions: List<SessionInfo> = emptyList(),
    val hasMore: Boolean = false,
    val nextBefore: SessionId? = null,
    val settledCount: Int = 0,
)

/** [finished] holds unread Sessions. */
data class RepositoryState(
    val sessions: Map<SessionId, SessionData> = emptyMap(),
    val lists: Map<AgentId, SessionList> = emptyMap(),
    val skills: Map<AgentId, List<SkillInfo>> = emptyMap(),
    val finished: Set<SessionId> = emptySet(),
    val settled: Set<SessionId> = emptySet(),
)

/**
 * Process-wide cache of the connected Server's Sessions, kept current from its events: session lists and statuses for
 * every Agent shown, and the transcripts of the last [MAX_CACHED] Sessions opened, each subscribed so returning to one
 * needs no reload. Work belongs to the connected Server and runs on the main dispatcher.
 */
class SessionRepository(private val notifications: Notifications, internal val connection: ConnectedServer, private val prefs: Preferences? = null) : ServerBound {
    val state: StateFlow<RepositoryState>
        field = MutableStateFlow(RepositoryState())

    private val scope get() = connection.scope
    private val client get() = connection.client
    private var attached: Job? = null
    private var settledKey: String? = null
    private var serverInbox = false
    private val inboxInfo = mutableMapOf<SessionId, SessionInfo>()
    private val pendingSettles = mutableMapOf<SessionId, UpdateSessionParams>()
    private val pendingSeen = mutableSetOf<SessionId>()
    private var settleWrites = Mutex()
    private val statuses = mutableMapOf<SessionId, SessionStatus>()
    /** Cached Sessions, least recently viewed first. */
    private val recent = mutableListOf<SessionId>()
    private val catchingUp = mutableMapOf<SessionId, Any>()
    private val loadingLists = mutableSetOf<AgentId>()
    private val listChanges = mutableMapOf<AgentId, MutableMap<SessionId, SessionInfo>>()
    private val countRevisions = mutableMapOf<AgentId, Int>()
    private val refreshingCounts = mutableSetOf<AgentId>()
    private val replies = mutableSetOf<SessionId>()
    private val completions = mutableSetOf<String>()
    private var viewing: SessionId? = null
    private val views = mutableMapOf<AgentId, WatchedView<SessionPage>>()
    private val viewJobs = mutableMapOf<AgentId, Job>()
    private var viewWrites = Mutex()
    private val recentAgents = mutableListOf<AgentId>()
    private var selectedAgent: AgentId? = null
    private var agents: Set<AgentId>? = null
    private val livePages = mutableMapOf<AgentId, SessionPage>()
    private val favoriteChanges = mutableMapOf<AgentId, MutableMap<SessionId, SessionInfo>>()
    private val pagedAgents = mutableSetOf<AgentId>()
    private val recoveries = mutableMapOf<SessionId, Job>()
    private val buffered = mutableMapOf<SessionId, MutableList<SessionUpdate>>()
    private val subscribeAgain = mutableSetOf<SessionId>()
    private var streamRevision = 0L

    override fun attach(client: KinuvoClient) {
        attached?.cancel()
        client.lastConnect?.capabilities?.let(::configureInbox)
        attached = scope.launch {
            launch { client.events(SessionOperations.Updates).collect(::onUpdate) }
            launch { client.events(SessionOperations.SessionChanged).collect(::onChanged) }
            launch {
                client.foreground.collect { inboxInfo[viewing]?.let(::recordInbox) }
            }
            var migration: Job? = null
            client.refreshes {
                migration?.cancel()
                val capabilities = client.lastConnect?.capabilities
                capabilities?.let(::configureInbox)
                resync()
                if (serverInbox && capabilities != null)
                    migration = launch { catching { migrateSettled(client, "sessions.settled.${capabilities.serverId}") } }
            }
        }
    }

    override fun detach() { clear() }

    internal fun loadSettled(serverId: String) {
        val key = "sessions.settled.$serverId"
        if (settledKey == key) return
        settledKey = key
        state.update { it.withLocalSettled(storedSettled(key)) }
    }

    private fun storedSettled(key: String): Set<SessionId> = runCatching {
        prefs?.get(key)?.let { ProtocolJson.decodeFromString(SettledSessions, it) }
    }.getOrNull().orEmpty()

    private fun saveSettled(key: String, sessions: Set<SessionId>) =
        runCatching { prefs?.set(key, sessions.takeIf { it.isNotEmpty() }?.let { ProtocolJson.encodeToString(SettledSessions, it) }) }

    private fun configureInbox(capabilities: ServerCapabilities) {
        val supported = capabilities.supports(ServerFeature.SessionInbox)
        if (supported != serverInbox) {
            serverInbox = supported
            settledKey = null
            inboxInfo.clear()
            state.update { it.copy(settled = emptySet(), finished = emptySet()) }
            if (supported) state.value.lists.values.flatMap { it.sessions }.forEach { recordInbox(it, fromPage = true) }
        }
        if (!supported) loadSettled(capabilities.serverId)
    }

    fun settle(sessionId: SessionId, settled: Boolean) {
        val client = client ?: return
        val before = state.value.settled
        val after = if (settled) before + sessionId else before - sessionId
        if (after == before) return
        if (serverInbox) {
            val info = inboxInfo[sessionId] ?: return
            val params = UpdateSessionParams(info.agentId, sessionId, settled = settled)
            pendingSettles[sessionId] = params
            recordInbox(info)
            scope.launch {
                settleWrites.withLock {
                    if (!serverInbox || pendingSettles[sessionId] !== params) return@withLock
                    val original = inboxInfo[sessionId]
                    val saved = catching { connection.call { it.call(SessionOperations.Update, params) } }.getOrNull()
                    if (saved != null)
                        client.lastConnect?.capabilities?.serverId?.let { runCatching { forgetMigrated("sessions.settled.$it", sessionId) } }
                    if (pendingSettles[sessionId] === params) pendingSettles -= sessionId
                    val latest = inboxInfo[sessionId]
                    (saved?.takeIf { latest === original } ?: latest)?.let { recordInbox(it) }
                }
            }
        } else {
            settledKey?.let { saveSettled(it, after) }
            state.update { it.withLocalSettled(after) }
        }
    }

    private fun forgetMigrated(key: String, id: SessionId) {
        val stored = storedSettled(key)
        if (id in stored) saveSettled(key, stored - id).getOrThrow()
    }

    private suspend fun migrateSettled(client: KinuvoClient, key: String) {
        val remaining = storedSettled(key).toMutableSet()
        if (remaining.isEmpty()) return
        for (agent in client.call(AgentOperations.List, Unit)) {
            var before: SessionId? = null
            do {
                val page = client.call(SessionOperations.List, SessionsParams(agent.id, before = before))
                for (info in page.sessions + page.favorites) {
                    if (!remaining.remove(info.id)) continue
                    settleWrites.withLock {
                        if (info.id in storedSettled(key)) {
                            val original = inboxInfo[info.id]
                            val saved = client.call(SessionOperations.Update, UpdateSessionParams(agent.id, info.id, settled = true))
                            currentCoroutineContext().ensureActive()
                            forgetMigrated(key, info.id)
                            if (inboxInfo[info.id] === original) recordInbox(saved)
                        }
                    }
                }
                if (remaining.isEmpty()) return
                before = page.sessions.lastOrNull()?.id.takeIf { page.hasMore }
            } while (before != null)
        }
        // IDs whose Sessions have since been deleted have no owner to migrate.
        prefs?.set(key, null)
    }

    /** Shows what this Device last saw until the Server is reached; reconnecting catches the Sessions up from there. */
    internal fun restore(lists: Map<AgentId, SessionList>, sessions: Map<SessionId, CachedSession>, capabilities: ServerCapabilities?) {
        recent += sessions.keys
        state.update { it.copy(lists = lists,
            sessions = sessions.mapValues { (_, s) -> SessionData(s.agentId, s.firstSeq, s.entries, loaded = true, receivedAt = s.receivedAt, rewrite = s.rewrite, entryRunIds = s.entries.indices.map { s.entryRunIds.getOrNull(it) }) }) }
        capabilities?.let(::configureInbox)
        if (!serverInbox) state.update { it.withLocalSettled(it.settled) }
    }

    /** The cached Sessions, each with up to its last [MAX_SAVED] entries. */
    internal fun saved(): Map<SessionId, CachedSession> = state.value.sessions.filterValues { it.loaded }.mapValues { (_, d) ->
        val drop = (d.entries.size - MAX_SAVED).coerceAtLeast(0)
        CachedSession(d.agentId, d.firstSeq + drop, d.entries.drop(drop), d.receivedAt, d.rewrite, d.entryRunIds.drop(drop))
    }

    /** [sessionId] is on screen (null: a new Session): keeps it cached and subscribed, and clears its finished mark. */
    fun view(agentId: AgentId, sessionId: SessionId?) = scope.launch {
        val previous = viewing
        viewing = sessionId
        client?.setViewing(sessionId)
        if (serverInbox && previous != sessionId) inboxInfo[previous]?.let(::recordInbox)
        if (sessionId == null) return@launch
        state.update { it.copy(finished = it.finished - sessionId) }
        recent -= sessionId
        recent += sessionId
        if (sessionId !in state.value.sessions) {
            put(sessionId, SessionData(agentId))
            subscribe(sessionId)
        }
        while (recent.size > MAX_CACHED) evict(SessionId(recent.first().value))
        if (serverInbox && viewing == sessionId) refreshViewed(agentId, sessionId)
    }

    internal fun leaveView() {
        val previous = viewing
        viewing = null
        client?.setViewing(null)
        if (serverInbox) inboxInfo[previous]?.let(::recordInbox)
    }

    private suspend fun refreshViewed(agentId: AgentId, id: SessionId, refresh: Boolean = false) {
        val known = inboxInfo[id]
        if (known != null && !refresh) recordInbox(known)
        else {
            val info = catching { connection.call { it.call(SessionOperations.Get, SessionParams(agentId, id)) } }.getOrNull() ?: return
            if (serverInbox && inboxInfo[id] === known) recordInbox(info)
        }
    }

    /** Loads the first page of [agentId]'s Sessions, or with [more] the next one. */
    fun loadSessions(agentId: AgentId, more: Boolean = false): Job = scope.launch {
        val client = client ?: return@launch
        val list = state.value.lists[agentId] ?: SessionList()
        if (agents?.contains(agentId) == false) return@launch
        if (!more && client.servesView(SessionOperations.Sessions.name) && watchSessions(client, agentId)) return@launch
        if ((more && !list.hasMore) || !loadingLists.add(agentId)) return@launch
        val generation = streamRevision
        var completed = false
        listChanges[agentId] = mutableMapOf()
        try {
            val revision = countRevisions[agentId]
            val page = connection.call { it.call(SessionOperations.List, SessionsParams(agentId, before = list.nextBefore.takeIf { more })) }.withFavorites(agentId)
            currentCoroutineContext().ensureActive()
            val staleCount = revision != countRevisions[agentId]
            val changes = listChanges.remove(agentId).orEmpty()
            (page.sessions + page.favorites).filterNot { it.id in changes }.forEach { recordStatus(it, fromPage = true) }
            if (agents?.contains(agentId) == false) return@launch
            if (more) pagedAgents += agentId else pagedAgents -= agentId
            val loaded = (if (more) state.value.lists[agentId]?.sessions.orEmpty() else emptyList()) + page.favorites + page.sessions
            val sessions = (loaded.filterNot { it.id in changes } + changes.values.filter { it.inChats }).distinctBy { it.id.value }.sortedWith(SessionOrder)
            val nextBefore = page.sessions.lastOrNull()?.id.takeIf { page.hasMore }
            state.update { s ->
                val count = when {
                    !serverInbox -> sessions.localSettledCount(s.settled)
                    more || staleCount -> s.lists[agentId]?.settledCount ?: 0
                    else -> page.settledCount
                }
                s.copy(lists = s.lists + (agentId to SessionList(sessions, page.hasMore, nextBefore, count)))
            }
            if (serverInbox && !more && staleCount) refreshSettledCount(agentId)
            completed = true
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        } finally {
            if (connection.isCurrent()) {
                listChanges -= agentId
                loadingLists -= agentId
                if (!completed && generation != streamRevision) loadSessions(agentId)
                else if (!more && client.servesView(SessionOperations.Sessions.name)) watchSessions(client, agentId)
            }
        }
    }

    private suspend fun SessionPage.withFavorites(agentId: AgentId): SessionPage {
        var before = favoritesNextBefore
        if (before == null) return this
        val all = favorites.toMutableList()
        while (before != null) {
            val page = connection.call { it.call(SessionOperations.List, SessionsParams(agentId, before = before, favoritesOnly = true)) }
            all += page.sessions
            before = page.sessions.lastOrNull()?.id.takeIf { page.hasMore }
        }
        return copy(favorites = all.distinctBy { it.id }, favoritesNextBefore = null)
    }

    internal fun retainAgents(ids: Set<AgentId>) {
        agents = ids
        recentAgents.retainAll(ids)
        if (selectedAgent !in ids) selectedAgent = null
        state.update { it.copy(lists = it.lists.filterKeys { id -> id in ids }) }
        scope.launch {
            viewWrites.withLock { views.keys.filter { agents?.contains(it) == false }.forEach { releaseView(it) } }
        }
    }

    internal fun showAgent(agent: AgentId) {
        selectedAgent = agent
        recentAgents.remove(agent)
        recentAgents += agent
        scope.launch {
            val client = client ?: return@launch
            if (client.servesView(SessionOperations.Sessions.name)) watchSessions(client, agent)
            else if (agent !in state.value.lists) loadSessions(agent)
        }
    }

    private suspend fun releaseView(agent: AgentId) {
        viewJobs.remove(agent)?.cancel()
        livePages -= agent
        views.remove(agent)?.close()
    }

    private suspend fun watchSessions(client: KinuvoClient, agent: AgentId): Boolean = viewWrites.withLock {
        if (agents?.contains(agent) == false) return@withLock false
        if (agent in views) return@withLock true
        if (views.size >= StreamEvents.MaxViews) {
            if (agent != selectedAgent) return@withLock false
            val oldest = views.keys.filter { it != selectedAgent }.minBy { recentAgents.indexOf(it) }
            releaseView(oldest)
        }
        val view = client.watch(SessionOperations.Sessions, SessionListParams(agent), SessionPage::apply)
        views[agent] = view
        if (agent !in recentAgents) recentAgents.add(0, agent)
        viewJobs[agent] = scope.launch {
            var resets = -1
            var generation: Long? = null
            var failures = 0
            val readiness = combine(client.streamOpenings ?: flowOf(null), client.state) { opening, state ->
                opening?.generation to (state is ConnectionState.Connected)
            }.distinctUntilChanged()
            combine(view.state, view.resets, readiness) { page, count, opening -> Triple(page, count, opening) }.collectLatest { (snapshot, count, opening) ->
                if (snapshot == null || !opening.second) return@collectLatest
                if (generation != opening.first) failures = 0
                generation = opening.first
                if (resets != count) pagedAgents -= agent
                resets = count
                val changes = mutableMapOf<SessionId, SessionInfo>()
                favoriteChanges[agent] = changes
                var page: SessionPage = snapshot
                try {
                    while (failures < 3) {
                        if (failures > 0) delay(250L shl (failures - 1))
                        try {
                            page = snapshot.withFavorites(agent)
                            failures = 0
                            break
                        } catch (e: Exception) {
                            currentCoroutineContext().ensureActive()
                            if (e is CancellationException) return@collectLatest
                            failures++
                        }
                    }
                    page = page.copy(favorites = (page.favorites.filterNot { it.id in changes } +
                        changes.values.filter { it.favorite && it.inChats }).sortedWith(SessionOrder))
                } finally {
                    if (favoriteChanges[agent] === changes) favoriteChanges -= agent
                }
                val previous = livePages.put(agent, page)
                val live = (page.favorites + page.sessions).distinctBy { it.id }
                live.forEach { recordStatus(it, fromPage = true) }
                state.update { state ->
                    val list = state.lists[agent]
                    val paged = agent in pagedAgents
                    val replaced = previous?.let { it.sessions + it.favorites }.orEmpty().map { it.id }.toSet()
                    val older = if (paged) list?.sessions.orEmpty().filter { info ->
                        info.id !in replaced || page.hasMore && page.sessions.lastOrNull()?.let { SessionOrder.compare(info, it) > 0 } == true
                    } else emptyList()
                    val sessions = (live + older).distinctBy { it.id }.sortedWith(SessionOrder)
                    state.copy(lists = state.lists + (agent to SessionList(
                        sessions, if (paged) list?.hasMore == true else page.hasMore,
                        if (paged) list?.nextBefore else page.sessions.lastOrNull()?.id.takeIf { page.hasMore },
                        if (serverInbox) page.settledCount else sessions.localSettledCount(state.settled),
                    )))
                }
            }
        }
        true
    }

    fun loadSkills(agentId: AgentId) = scope.launch {
        val skills = catching { connection.call { it.call(SkillOperations.List, AgentRef(agentId)) } }.getOrNull() ?: return@launch
        state.update { it.copy(skills = it.skills + (agentId to skills)) }
    }

    /** Prepends the page of entries before the cached window. */
    fun loadOlder(sessionId: SessionId) = scope.launch {
        if (client == null) return@launch
        val data = state.value.sessions[sessionId]?.takeIf { it.hasOlder && !it.loadingOlder } ?: return@launch
        val revision = streamRevision
        put(sessionId, data.copy(loadingOlder = true))
        var before = data.firstSeq
        val older = mutableListOf<SessionChange.Entry>()
        // Pages the chat shows nothing of (discarded runs, records, settings) would leave nothing new to see, so keep going back.
        while (before > 0 && SessionData(data.agentId, entries = older.map { it.entry }).items.all { it is ChatItem.Measurement }) {
            val page = catching { connection.call { it.call(SessionOperations.History, HistoryParams(data.agentId, sessionId, before = before)) } }.getOrNull()
            if (page.isNullOrEmpty()) break
            older.addAll(0, page)
            before = page.first().seq
        }
        val now = state.value.sessions[sessionId] ?: return@launch
        put(sessionId, if (revision != streamRevision || data.rewrite != now.rewrite || older.isEmpty() || now.firstSeq != data.firstSeq) now.copy(loadingOlder = false)
            else now.copy(firstSeq = older.first().seq, entries = older.map { it.entry } + now.entries, entryRunIds = older.map { it.runId } + now.entryRunIds, loadingOlder = false))
    }

    suspend fun createSession(agentId: AgentId): SessionInfo = call { it.call(SessionOperations.Create, AgentRef(agentId)) }

    suspend fun send(agentId: AgentId, sessionId: SessionId, text: String, attachments: List<String> = emptyList(), voice: Boolean = false, submissionId: String? = null, action: SurfaceAction? = null, delivery: SendDelivery = SendDelivery.Turn, discovery: Boolean = false) =
        call {
            it.call(ChatOperations.Send, SendParams(agentId, sessionId, text, attachments, voice, submissionId, action, delivery, discovery)).also {
                currentCoroutineContext().ensureActive()
                if (!serverInbox) settle(sessionId, settled = false)
            }
        }

    suspend fun update(agentId: AgentId, sessionId: SessionId, title: String? = null, favorite: Boolean? = null): SessionInfo =
        call {
            val before = inboxInfo[sessionId]
            it.call(SessionOperations.Update, UpdateSessionParams(agentId, sessionId, title, favorite)).also { info ->
                currentCoroutineContext().ensureActive()
                if (!serverInbox || inboxInfo[sessionId] === before) onChanged(info)
            }
        }

    suspend fun resume(sessionId: SessionId) = call { it.call(ExecutionOperations.Resume, ExecutionRef(sessionId.value)) }

    suspend fun close(sessionId: SessionId) = call { it.call(ExecutionOperations.Close, ExecutionRef(sessionId.value)) }

    /** Answers the pending request [requestId]; false when another Device answered first or it is gone. */
    suspend fun respond(sessionId: SessionId, requestId: InteractionId, answer: InteractionAnswer): Boolean =
        call { it.call(SessionOperations.Respond, RespondParams(sessionId, requestId, answer)) }

    suspend fun stop(sessionId: SessionId) = call { it.call(ChatOperations.Stop, StopParams(sessionId)) }

    private suspend fun <T> call(block: suspend (KinuvoClient) -> T): T =
        connection.call(block)

    private fun onUpdate(update: SessionUpdate) {
        val id = update.sessionId
        var data = state.value.sessions[id]?.takeIf { it.agentId == update.agentId } ?: return
        buffered[id]?.let { it += update; return }
        val change = update.change
        if (change is SessionChange.Snapshot && data.loaded && data.rewrite == change.snapshot.rewrite && data.seen < change.snapshot.firstSeq) {
            recover(update, data, change.snapshot)
            return
        }
        if (change is SessionChange.Run && change.event is AgUiEvent.RunStarted && change.index == 0 &&
            !data.run.running && data.run.position?.runId != change.runId)
            data = data.copy(run = data.run.expect(change.runId))
        if (change is SessionChange.Run && !data.run.accepts(change)) {
            if (data.run.position?.let { it.runId == change.runId && change.index > it.index + 1 } == true)
                scope.launch { subscribe(id) }
            return
        }
        if (change is SessionChange.Continued) {
            change.entries.forEachIndexed { i, entry -> onUpdate(update.copy(change = SessionChange.Entry(change.firstSeq + i, entry, change.entryRunIds.getOrNull(i)))) }
            change.run.forEach { onUpdate(update.copy(change = it)) }
            return
        }
        val event = when (change) {
            is SessionChange.Item -> change.event
            is SessionChange.Run -> change.event.asAgentEvent(data)
            else -> null
        }
        if (data.live.executionPhase != null) {
            when {
                event is AgentEvent.RunStarted -> replies -= id
                change is SessionChange.Entry && change.entry is SessionEntry.AssistantMessage -> replies += id
                change is SessionChange.Entry && change.entry is SessionEntry.Notice -> replies -= id
                event is AgentEvent.RunError || event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Lost -> replies -= id
                event is AgentEvent.RunFinished && replies.remove(id) && !event.cancelled && data.live.executionPhase != ExecutionPhase.Lost && completions.add("$id:${event.runId}") -> {
                    notifications.post(Notice.RunFinished(update.agentId, id))
                    if (!serverInbox || statuses[id] != SessionStatus.Idle) markFinished(id)
                }
            }
        }
        when (change) {
            is SessionChange.Snapshot -> {
                val snapshot = change.snapshot
                val continuing = data.loaded && data.rewrite == snapshot.rewrite && snapshot.firstSeq in data.firstSeq..data.seen && snapshot.seq >= data.seen
                val entries = if (continuing) {
                    val prefix = data.entries.take(snapshot.firstSeq - data.firstSeq)
                    val covered = prefix + snapshot.entries
                    covered + data.entries.drop(covered.size)
                } else snapshot.entries
                val snapshotIds = snapshot.entries.indices.map { snapshot.entryRunIds.getOrNull(it) }
                val entryRunIds = if (continuing) {
                    val covered = data.entryRunIds.take(snapshot.firstSeq - data.firstSeq) + snapshotIds
                    covered + data.entryRunIds.drop(covered.size)
                } else snapshotIds
                val active = snapshot.run.firstOrNull()?.runId
                val committed = committedIds(entries, entryRunIds, active)
                val initial = snapshot.run.firstOrNull()?.let { AgUiRunState().expect(it.runId) } ?: AgUiRunState()
                val run = snapshot.run.fold(initial) { run, item -> run.on(item, committed) }
                    .let { if (it.running) it.copy(done = committed) else it }
                put(id, data.copy(firstSeq = if (continuing) data.firstSeq else snapshot.firstSeq, entries = entries, live = snapshot.state, run = run, loaded = true, rewrite = snapshot.rewrite, entryRunIds = entryRunIds, loadingOlder = false))
            }
            is SessionChange.Entry -> when {
                change.seq < data.seen -> log.info { "session.seq.dropped session=${id.value} seq=${change.seq} seen=${data.seen}" }
                change.seq > data.seen -> {
                    log.warn { "session.seq.gap session=${id.value} seq=${change.seq} expected=${data.seen}" }
                    scope.launch { subscribe(id) }
                }
                else -> put(id, data.copy(entries = data.entries + change.entry, live = data.live.on(change.entry), run = if (change.runId == null || change.runId == data.run.runId) data.run.committed(change.entry) else data.run,
                    entryRunIds = data.entryRunIds + change.runId), received = true)
            }
            is SessionChange.Run -> {
                val committed = if (change.event is AgUiEvent.RunStarted) committedIds(data.entries, data.entryRunIds, change.runId) else emptySet()
                put(id, data.copy(run = data.run.on(change, committed), live = event?.let(data.live::on) ?: data.live), received = true)
            }
            is SessionChange.Item -> put(id, data.copy(live = data.live.on(change.event)), received = true)
            is SessionChange.Continued -> Unit
        }
    }

    private fun recover(update: SessionUpdate, saved: SessionData, snapshot: SessionSnapshot) {
        val id = update.sessionId
        val revision = streamRevision
        val pending = mutableListOf<SessionUpdate>()
        buffered[id] = pending
        val recovery = scope.launch(start = CoroutineStart.LAZY) {
            try {
                var after = saved.seen
                val entries = mutableListOf<SessionChange.Entry>()
                while (after < snapshot.seq) {
                    val page = connection.call { it.call(SessionOperations.HistoryRange,
                        HistoryRangeParams(saved.agentId, id, after, snapshot.seq, snapshot.rewrite)) }
                    check(page.rewrite == snapshot.rewrite && page.next > after && page.next <= snapshot.seq)
                    check(page.entries.map { it.seq } == (after until page.next).toList())
                    entries += page.entries
                    after = page.next
                }
                currentCoroutineContext().ensureActive()
                val latest = state.value.sessions[id] ?: return@launch
                if (revision != streamRevision) return@launch
                if (latest.seen != saved.seen || latest.rewrite != saved.rewrite) {
                    buffered -= id
                    subscribe(id)
                    return@launch
                }
                put(id, latest.copy(entries = latest.entries + entries.map { it.entry }, entryRunIds = latest.entryRunIds + entries.map { it.runId }))
                buffered -= id
                onUpdate(update.copy(change = SessionChange.Snapshot(snapshot.copy(firstSeq = snapshot.seq, entries = emptyList(), entryRunIds = emptyList()))))
                pending.forEach(::onUpdate)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (revision == streamRevision) {
                    buffered -= id
                    // Nothing partial was published; a fresh snapshot chooses the current rewrite epoch.
                    subscribe(id)
                }
            } finally {
                if (revision == streamRevision) {
                    if (buffered[id] === pending) buffered -= id
                    if (recoveries[id] === currentCoroutineContext()[Job]) recoveries -= id
                }
            }
        }
        recoveries[id] = recovery
        recovery.start()
    }

    private fun onChanged(info: SessionInfo) {
        val before = recordStatus(info)
        // A Routine's Sessions join the chats once they have something for the user; its finished runs are announced as Routine runs.
        listChanges[info.agentId]?.set(info.id, info)
        favoriteChanges[info.agentId]?.set(info.id, info)
        val page = livePages[info.agentId]
        val overflow = info.agentId in views && page != null && page.sessions.none { it.id == info.id } &&
            (info.favorite || page.favorites.any { it.id == info.id })
        if (overflow) livePages[info.agentId] = page!!.copy(favorites =
            (page.favorites.filterNot { it.id == info.id } + listOf(info).filter { it.favorite && it.inChats }).sortedWith(SessionOrder))
        state.update { s ->
            if (info.agentId in views && info.agentId !in pagedAgents && !overflow) return@update s
            val list = s.lists[info.agentId] ?: return@update s
            val others = list.sessions.filter { it.id != info.id }
            val sessions = if (!info.inChats || overflow && !info.favorite && info.agentId !in pagedAgents) others
                else if (others.size < list.sessions.size) list.sessions.map { if (it.id == info.id) info else it }
                else (others + info).sortedWith(SessionOrder)
            val count = if (serverInbox) list.settledCount else sessions.localSettledCount(s.settled)
            s.copy(lists = s.lists + (info.agentId to list.copy(sessions = sessions, settledCount = count)))
        }
        if (info.routine != null) {
            if (before != SessionStatus.Waiting && info.status == SessionStatus.Waiting) notifications.post(Notice.ApprovalNeeded(info.agentId, info.id))
            if (before != null && before != SessionStatus.Idle && info.status == SessionStatus.Idle && info.inChats) {
                if (!serverInbox) markFinished(info.id)
            }
            return
        }
        if (before == info.status || before == null && info.status == SessionStatus.Idle) return
        when (info.status) {
            SessionStatus.Waiting -> notifications.post(Notice.ApprovalNeeded(info.agentId, info.id))
            SessionStatus.Idle -> {
                val external = state.value.sessions[info.id]?.live?.executionPhase != null ||
                    connection.config.state.value[info.agentId]?.details?.info?.executionKind?.let { it != ExecutionKind.Native } == true ||
                    connection.harnesses.state.value.catalog?.agents?.any { it.id == info.agentId } == true
                if (external) return
                notifications.post(Notice.RunFinished(info.agentId, info.id))
                if (!serverInbox) markFinished(info.id)
                // A run may have created or edited Skills.
                if (info.agentId in state.value.skills) loadSkills(info.agentId)
            }
            SessionStatus.Running -> Unit
        }
    }

    private fun recordStatus(info: SessionInfo, fromPage: Boolean = false): SessionStatus? {
        val before = statuses.put(info.id, info.status)
        if (serverInbox) recordInbox(info, fromPage)
        else if (before != info.status && info.status != SessionStatus.Idle) settle(info.id, settled = false)
        return before
    }

    private fun recordInbox(info: SessionInfo, fromPage: Boolean = false) {
        val id = info.id
        val previous = inboxInfo.put(id, info)
        val agent = info.agentId
        val viewingNow = viewing == id && client?.foreground?.value == true
        val settled = pendingSettles[id]?.settled ?: info.settled
        state.update { s ->
            s.copy(
                settled = if (settled) s.settled + id else s.settled - id,
                finished = if (info.unread && !viewingNow) s.finished + id else s.finished - id,
            )
        }
        if (agent !in views && !fromPage && (agent in state.value.lists || agent in loadingLists) &&
            (previous == null || previous.settled != info.settled || previous.favorite != info.favorite || previous.inChats != info.inChats)) {
            countRevisions[agent] = (countRevisions[agent] ?: 0) + 1
            refreshSettledCount(agent)
        }
        if (info.unread && viewingNow) markSeen(info)
    }

    private fun refreshSettledCount(agentId: AgentId) = scope.launch {
        if (client == null) return@launch
        if (!refreshingCounts.add(agentId)) return@launch
        try {
            var revision: Int?
            var page: SessionPage
            do {
                revision = countRevisions[agentId]
                page = catching { connection.call { it.call(SessionOperations.List, SessionsParams(agentId, limit = 1)) } }.getOrNull() ?: return@launch
                currentCoroutineContext().ensureActive()
            } while (revision != countRevisions[agentId])
            if (serverInbox) state.update { s ->
                val list = s.lists[agentId] ?: return@update s
                s.copy(lists = s.lists + (agentId to list.copy(settledCount = page.settledCount)))
            }
        } finally {
            if (connection.isCurrent()) refreshingCounts -= agentId
        }
    }

    private fun markSeen(info: SessionInfo) {
        val client = client ?: return
        if (client.state.value !is ConnectionState.Connected || !pendingSeen.add(info.id)) return
        scope.launch {
            val saved = catching { connection.call { it.call(SessionOperations.Update, UpdateSessionParams(info.agentId, info.id, seen = true)) } }.getOrNull()
            pendingSeen -= info.id
            if (serverInbox && saved != null) recordInbox(inboxInfo[info.id]?.takeUnless { it === info } ?: saved)
        }
    }

    private fun markFinished(sessionId: SessionId) {
        if (sessionId == viewing && (!serverInbox || client?.foreground?.value == true)) return
        if (!serverInbox) settle(sessionId, settled = false)
        state.update { it.copy(finished = it.finished + sessionId) }
    }

    /** Subscribes to [sessionId] from what's held, or a fresh snapshot window when nothing is. */
    private suspend fun subscribe(sessionId: SessionId) {
        val client = client ?: return
        val data = state.value.sessions[sessionId] ?: return
        if (sessionId in catchingUp) { subscribeAgain += sessionId; return }
        val request = Any()
        catchingUp[sessionId] = request
        try {
            client.call(SessionOperations.Subscribe, SubscribeParams(data.agentId, sessionId, after = if (data.loaded) data.seen else null, rewrite = data.rewrite))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        } finally {
            if (connection.isCurrent() && catchingUp[sessionId] === request) {
                catchingUp -= sessionId
                if (subscribeAgain.remove(sessionId)) scope.launch { subscribe(sessionId) }
            }
        }
    }

    /** After (re)connecting: subscriptions start over, so catch up every cached Session and refresh what's shown. */
    private fun resync() {
        streamRevision++
        recoveries.values.forEach { it.cancel() }
        recoveries.clear()
        buffered.clear()
        catchingUp.clear()
        subscribeAgain.clear()
        state.value.sessions.keys.forEach { scope.launch { subscribe(it) } }
        state.value.lists.keys.forEach { loadSessions(it) }
        state.value.skills.keys.forEach { loadSkills(it) }
        if (serverInbox) viewing?.let { id -> state.value.sessions[id]?.let { scope.launch { refreshViewed(it.agentId, id, refresh = true) } } }
    }

    private fun evict(sessionId: SessionId) {
        recent -= sessionId
        recoveries.remove(sessionId)?.cancel()
        buffered -= sessionId
        state.update { it.copy(sessions = it.sessions - sessionId) }
        val client = client ?: return
        scope.launch { catching { client.call(SessionOperations.Unsubscribe, UnsubscribeParams(sessionId)) } }
    }

    private fun clear() {
        attached?.cancel()
        streamRevision++
        recoveries.values.forEach { it.cancel() }
        recoveries.clear()
        buffered.clear()
        viewJobs.values.forEach { it.cancel() }
        viewJobs.clear()
        val released = views.values.toList()
        views.clear()
        viewWrites = Mutex()
        recentAgents.clear()
        selectedAgent = null
        agents = null
        livePages.clear()
        favoriteChanges.clear()
        pagedAgents.clear()
        scope.launch(start = CoroutineStart.UNDISPATCHED) { withContext(NonCancellable) { released.forEach { it.close() } } }
        viewing = null
        statuses.clear()
        replies.clear()
        completions.clear()
        recent.clear()
        catchingUp.clear()
        subscribeAgain.clear()
        loadingLists.clear()
        listChanges.clear()
        countRevisions.clear()
        refreshingCounts.clear()
        settledKey = null
        serverInbox = false
        inboxInfo.clear()
        pendingSettles.clear()
        pendingSeen.clear()
        settleWrites = Mutex()
        state.value = RepositoryState()
    }

    /** [received]: [data] holds what just arrived live, so its new replies get this Device's receipt time; history keeps none. */
    private fun put(sessionId: SessionId, data: SessionData, received: Boolean = false) =
        state.update { it.copy(sessions = it.sessions + (sessionId to if (received) data.withReceiptTimes(it.sessions[sessionId]) else data)) }

    private companion object {
        const val MAX_CACHED = 8
        const val MAX_SAVED = 100
        val SettledSessions = SetSerializer(SessionId.serializer())
    }
}

private fun committedIds(entries: List<SessionEntry>, runIds: List<String?>, run: String?): Set<String> =
    entries.flatMapIndexed { index, entry ->
        if (runIds.getOrNull(index)?.let { it != run } == true) emptyList() else entry.runIds()
    }.toSet()

private fun RepositoryState.withLocalSettled(settled: Set<SessionId>) = copy(settled = settled, lists = lists.mapValues { (_, list) ->
    list.copy(settledCount = list.sessions.localSettledCount(settled))
})

private fun List<SessionInfo>.localSettledCount(settled: Set<SessionId>) = count { it.id in settled && !it.favorite && it.inChats }

/** Transcript items with stable keys: a message keeps its key from live text to saved entry. */
private fun SessionData.chatItems(): List<ChatItem> {
    val items = mutableListOf<ChatItem>()
    val keys = mutableSetOf<String>()
    fun key(preferred: String?, seq: Int) = preferred?.takeIf { keys.add(it) } ?: "entry-$seq".also { keys += it }
    val reviews = entries.filterIsInstance<SessionEntry.ReflectionReview>().associate { it.proposalId to it.approved }
    val revised = entries.filterIsInstance<SessionEntry.ReflectionReview>().filter { it.approved && it.note != null }.map { it.proposalId }.toSet()
    val saved = entries.mapNotNull { it.identity() }.toSet()
    val drafts = entries.filterIsInstance<SessionEntry.Notice>().flatMap { it.draft }.mapNotNull { it.identity() }.toSet()
    val runStarts = mutableMapOf<String, Int>()
    val projected = entries + live.entries.filter { it.identity() !in saved && it.identity() !in drafts }
    projected.forEachIndexed { i, entry ->
        val seq = firstSeq + i
        when (entry) {
            is SessionEntry.UserMessage -> items += ChatItem.User(key(entry.submissionId?.let { "user-$it" }, seq), entry.text, entry.routine?.name, entry.attachments, parseTaskPrompt(entry.text)?.second, voice = entry.voice, action = entry.action, inputs = entry.inputs)
            is SessionEntry.VoiceCall -> items += ChatItem.VoiceCall(entry.id, entry.turns, entry.startedAt, entry.durationMillis)
            is SessionEntry.AssistantMessage -> items += ChatItem.Assistant(key(entry.messageId?.let { "text-$it" }, seq), entry.text, at = entry.writtenAt)
            is SessionEntry.Reasoning -> items += ChatItem.Reasoning(key((entry.messageId ?: entry.id)?.let { "reasoning-$it" }, seq), entry.text)
            is SessionEntry.ToolCall -> items += ChatItem.ToolCall(key("tool-${entry.id}", seq), entry.id, entry.name, entry.args, identity = entry.identity)
            is SessionEntry.ToolResult -> {
                val call = items.indexOfLast { it is ChatItem.ToolCall && it.callId == entry.id && it.result == null }
                if (call >= 0) items[call] = (items[call] as ChatItem.ToolCall).copy(result = entry.output, isError = entry.isError, attachments = entry.attachments, app = entry.app, appResult = entry.appResult)
                else items += ChatItem.ToolCall(key("tool-${entry.id}", seq), entry.id, entry.name, "", entry.output, entry.isError, identity = entry.identity, attachments = entry.attachments, app = entry.app, appResult = entry.appResult)
            }
            is SessionEntry.Measurement -> items += ChatItem.Measurement(key("metrics-${entry.metrics.id}", seq), entry.metrics)
            is SessionEntry.Reflection -> items += ChatItem.Reflection(key("reflection-${entry.id}", seq), entry.result, reviews, revised)
            is SessionEntry.Compaction -> items += ChatItem.Compaction(key(null, seq), entry.summary)
            is SessionEntry.ToolReport -> items += ChatItem.ToolReport(key(null, seq), entry.tool, entry.callId, entry.content, entry.children)
            is SessionEntry.Activation -> items += ChatItem.Activation(key(null, seq), entry.name, entry.content)
            is SessionEntry.ReflectionReview -> entry.result?.takeIf { it.proposals.isNotEmpty() }?.let {
                items += ChatItem.Reflection(key("reflection-review-${entry.proposalId}", seq), it, reviews, revised)
            }
            is SessionEntry.ContextBreak -> items += ChatItem.Notice(key(null, seq), "context_break", "New context", emptyList())
            is SessionEntry.Notice -> when {
                entry.code == "run_error" -> items += ChatItem.Error(key("notice-${entry.id}", seq), entry.message)
                entry.code == "warning" -> items += ChatItem.Error(key("notice-${entry.id}", seq), "⚠ ${entry.message}")
                entry.child == null -> items += ChatItem.Notice(key("notice-${entry.id}", seq), entry.code, entry.message, SessionData(agentId, entries = entry.draft).items)
            }
            is SessionEntry.RunStarted -> runStarts[entry.runId] = items.size
            is SessionEntry.RunEnded -> {
                val run = items.subList(runStarts[entry.runId] ?: 0, items.size)
                run.forEachIndexed { index, it -> if (it is ChatItem.ToolCall && it.result == null) run[index] = it.copy(stopped = true) }
                if (entry.outcome == RunEndOutcome.Failed("interrupted") && run.none { it is ChatItem.Notice && it.code == "execution_interrupted" })
                    items += ChatItem.Notice(key("interrupted-${entry.runId}", seq), "interrupted", "Interrupted before it finished. Send a message to continue.")
            }
            is SessionEntry.Started, is SessionEntry.Settings, is SessionEntry.Details, is SessionEntry.Context, is SessionEntry.Outcome, is SessionEntry.ContextHandoff, is SessionEntry.Unknown,
            is SessionEntry.InteractionResolved, is SessionEntry.Discarded -> Unit
        }
    }
    live.pending.forEach { request ->
        if (request.id in live.interactionChildren) return@forEach
        when (request) {
            is PendingInteraction.Approval -> {
                val call = items.indexOfLast { it is ChatItem.ToolCall && it.callId == request.toolCallId && it.result == null }
                if (call >= 0) items[call] = (items[call] as ChatItem.ToolCall).copy(approval = request)
                // An MCP App's own tool call asks outside a run, with no call in the list yet; a Workflow's Approval is no tool call at all.
                else if (request.toolCallName != WORKFLOW_APPROVAL) items += ChatItem.ToolCall(key("approval-${request.id}", -4), request.toolCallId, request.toolCallName, request.args, approval = request, identity = request.identity)
            }
            is PendingInteraction.Questions -> {
                val call = items.indexOfLast { it is ChatItem.ToolCall && it.callId == request.toolCallId && it.result == null }
                if (call >= 0) items[call] = (items[call] as ChatItem.ToolCall).copy(questions = request)
            }
            is PendingInteraction.Connect -> {
                val call = items.indexOfLast { it is ChatItem.ToolCall && it.callId == request.toolCallId && it.result == null }
                if (call >= 0) items[call] = (items[call] as ChatItem.ToolCall).copy(connect = request)
            }
            is PendingInteraction.HarnessApproval -> {
                val call = items.indexOfLast { it is ChatItem.ToolCall && it.callId == request.toolCallId && it.result == null }
                if (call >= 0) items[call] = (items[call] as ChatItem.ToolCall).copy(asked = true)
            }
            else -> Unit
        }
    }
    run.messages.forEachIndexed { index, message ->
        val prefix = if (message.reasoning) "reasoning" else "text"
        if (message.text.isEmpty() || "$prefix-${message.id}" in keys) return@forEachIndexed
        val id = key("$prefix-${message.id}", -10 - index)
        items += if (message.reasoning) ChatItem.Reasoning(id, message.text) else ChatItem.Assistant(id, message.text)
    }
    if (live.reasoning.isNotEmpty() && "reasoning-${live.messageId}" !in keys) items += ChatItem.Reasoning(key("reasoning-${live.messageId}", -1), live.reasoning)
    if (live.text.isNotEmpty() && "text-${live.messageId}" !in keys) items += ChatItem.Assistant(key("text-${live.messageId}", -2), live.text)
    live.reflectionId?.takeIf { "reflection-$it" !in keys }?.let { items += ChatItem.Reflection(key("reflection-$it", -3)) }
    return items.map { if (it is ChatItem.Assistant) it.copy(at = it.at ?: receivedAt[it.id]) else it }
}

private fun SessionData.withReceiptTimes(previous: SessionData?): SessionData {
    val before = previous?.items.orEmpty().mapTo(mutableSetOf()) { it.id }
    val fresh = items.filter { it is ChatItem.Assistant && it.at == null && it.id !in before && it.id !in receivedAt }
    if (fresh.isEmpty()) return this
    val now = Clock.System.now().toEpochMilliseconds()
    return copy(receivedAt = receivedAt + fresh.associate { it.id to now })
}

/** The Kinuvo item the client folds for a run event, kept in [SessionData.live] so status and replies follow the run. */
private fun AgUiEvent.asAgentEvent(data: SessionData): AgentEvent? = when (this) {
    is AgUiEvent.RunStarted -> AgentEvent.RunStarted(RunId(runId))
    is AgUiEvent.RunFinished -> when (outcome) {
        is RunOutcome.Interrupted -> AgentEvent.ExecutionPhaseChanged(ExecutionPhase.RequiresAction).takeIf { data.live.executionPhase != null }
        is RunOutcome.Cancelled -> AgentEvent.RunFinished(RunId(runId), cancelled = true)
        else -> AgentEvent.RunFinished(RunId(runId))
    }
    is AgUiEvent.RunError -> if (code == LOST_CODE) AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost) else AgentEvent.RunError(RunId(data.run.runId.orEmpty()), message)
    else -> null
}

private const val LOST_CODE = "kinuvo:lost"

/** The tool name a Workflow's Approval step asks under; it stands for the step, not for a tool. */
const val WORKFLOW_APPROVAL = "workflow_approval"

