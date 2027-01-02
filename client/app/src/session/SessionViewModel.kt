package kinuvo.app.session

import kinuvo.protocol.session.MessageInput
import kinuvo.protocol.surface.SurfaceAction
import kinuvo.app.connection.*
import kinuvo.app.agent.*
import kinuvo.app.navigation.*
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kinuvo.client.ConnectionState
import kinuvo.client.DisconnectedException
import kinuvo.client.KinuvoException
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.mcp.*
import kinuvo.protocol.model.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.session.*
import kinuvo.protocol.skill.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.usage.*
import kinuvo.protocol.tool.ToolNames
import kinuvo.app.session.CompletionSource
import kinuvo.client.userMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.builtins.ListSerializer

sealed interface ChatItem {
    data class VoiceCall(override val id: String, val turns: List<VoiceTurn>, val startedAt: Long, val durationMillis: Long) : ChatItem

    val id: String

    /** [routine] names the Routine that sent [text] on its schedule. */
    data class User(override val id: String, val text: String, val routine: String? = null, val attachments: List<Attachment> = emptyList(), val task: String? = null, val voice: Boolean = false, val action: SurfaceAction? = null, val inputs: List<MessageInput> = emptyList()) : ChatItem
    data class Assistant(override val id: String, val text: String, val at: Long? = null) : ChatItem
    data class Reasoning(override val id: String, val text: String) : ChatItem
    /** [callId] is the model's tool-call ID; [approval], [questions] or [connect] is set while the call waits on the user. */
    data class ToolCall(
        override val id: String,
        val callId: ToolCallId,
        val name: String,
        val args: String,
        val result: String? = null,
        val isError: Boolean = false,
        val approval: PendingInteraction.Approval? = null,
        val questions: PendingInteraction.Questions? = null,
        val connect: PendingInteraction.Connect? = null,
        /** Its harness asks about it, answered above the composer. */
        val asked: Boolean = false,
        val identity: ToolIdentity? = null,
        val attachments: List<Attachment> = emptyList(),
        /** The MCP App this call shows, with the tool's full result for it. */
        val app: McpAppRef? = null,
        val appResult: JsonObject? = null,
        /** Its run ended before the tool answered. */
        val stopped: Boolean = false,
    ) : ChatItem {
        val running get() = result == null && !stopped
        val waiting get() = asked || approval != null || questions != null || connect != null
        val trustHint get() = approval?.trustHint
        /** The user said no to it, which isn't a failure. The Server records only its output, so this reads that. */
        val denied get() = isError && result?.let { text -> Refusals.any(text::startsWith) } == true
        val denialNote get() = result?.takeIf { denied }?.substringAfter(" Note: ", "")?.ifBlank { null }
    }
    data class Measurement(override val id: String, val metrics: RequestMetrics) : ChatItem
    data class Notice(override val id: String, val code: String, val message: String, val draft: List<ChatItem> = emptyList()) : ChatItem
    data class Error(override val id: String, val message: String) : ChatItem
    data class Reflection(override val id: String, val result: ReflectionResult? = null, val reviews: Map<String, Boolean> = emptyMap(), val revised: Set<String> = emptySet()) : ChatItem
    data class Compaction(override val id: String, val summary: String) : ChatItem
    data class ToolReport(override val id: String, val tool: String, val callId: ToolCallId?, val content: String, val children: List<SubAgentCompletion> = emptyList()) : ChatItem

    data class Activation(override val id: String, val name: String, val content: String) : ChatItem
}

/** A transcript row: one item, or a run of reasoning and tool calls shown as one compact group. */
sealed interface ChatRow {
    val key: String

    data class Single(val item: ChatItem) : ChatRow {
        override val key get() = item.id
    }

    data class Steps(val steps: List<ChatItem>) : ChatRow {
        override val key get() = steps.first().id
        val tools get() = steps.filterIsInstance<ChatItem.ToolCall>()
        val failed get() = tools.count { it.isError && !it.denied }
    }
}

/** Groups consecutive steps; anything waiting on the user, and results the user should see, stay on their own row. */
fun List<ChatItem>.rows(): List<ChatRow> {
    val rows = mutableListOf<ChatRow>()
    var steps = mutableListOf<ChatItem>()
    for (item in withoutRepeatedWaits()) {
        if (item is ChatItem.Measurement) continue
        if (item.isStep()) steps += item
        else {
            if (steps.isNotEmpty()) rows += ChatRow.Steps(steps).also { steps = mutableListOf() }
            rows += ChatRow.Single(item)
        }
    }
    if (steps.isNotEmpty()) rows += ChatRow.Steps(steps)
    return rows
}

fun List<ChatItem>.finishedReplies(running: Boolean): Set<String> {
    val replies = mutableSetOf<String>()
    var last: ChatItem? = null
    for (item in this) when (item) {
        is ChatItem.User -> {
            (last as? ChatItem.Assistant)?.let { replies += it.id }
            last = item
        }
        is ChatItem.Assistant, is ChatItem.Reasoning, is ChatItem.ToolCall, is ChatItem.Error, is ChatItem.Notice, is ChatItem.VoiceCall -> last = item
        else -> Unit
    }
    if (!running) (last as? ChatItem.Assistant)?.let { replies += it.id }
    return replies
}

fun List<ChatItem>.requestMetrics(): List<RequestMetrics> = flatMap {
    when (it) {
        is ChatItem.Measurement -> listOf(it.metrics)
        is ChatItem.Reflection -> it.result?.measurements.orEmpty()
        else -> emptyList()
    }
}.distinctBy { it.id }.sortedByDescending { it.at }

private fun ChatItem.isStep() = when (this) {
    is ChatItem.Reasoning -> true
    // Sub-agent calls stay on their own row, so the children they run are never folded away.
    is ChatItem.ToolCall -> if (name in SUB_AGENT_TOOLS) false
        else if (name == "generate_image") waiting || isError
        else !waiting && !((name in setOf("ask_user", "artifact", "show_ui", "show_html") || app != null) && result != null && !isError)
    else -> false
}

val SUB_AGENT_TOOLS = setOf(ToolNames.AGENTS_SPAWN, ToolNames.AGENTS_WAIT, ToolNames.AGENTS_SEND, ToolNames.AGENTS_CANCEL)

/** Children an `agents_wait` returned, from `{children}` or the older bare array. */
fun ChatItem.ToolCall.waitedChildren(): List<SubAgentState> {
    val json = result?.takeIf { name == ToolNames.AGENTS_WAIT && !isError }?.let { runCatching { ProtocolJson.parseToJsonElement(it) }.getOrNull() } ?: return emptyList()
    val array = (json as? JsonObject)?.get("children") ?: json
    return runCatching { ProtocolJson.decodeFromJsonElement(ListSerializer(SubAgentState.serializer()), array) }.getOrDefault(emptyList())
}

/** A finished `agents_wait` that returned before its children did. */
fun ChatItem.ToolCall.waitTimedOut(): Boolean {
    val json = result?.takeIf { name == ToolNames.AGENTS_WAIT && !isError }?.let { runCatching { ProtocolJson.parseToJsonElement(it) }.getOrNull() } ?: return false
    val flag = ((json as? JsonObject)?.get("timed_out") as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
    return flag ?: waitedChildren().any { it.status == SubAgentStatus.Running }
}

private fun ChatItem.ToolCall.waitIds() = runCatching {
    (ProtocolJson.parseToJsonElement(args) as JsonObject)["session_ids"].toString()
}.getOrNull()

/** Waits that timed out and were repeated on the same children, so polling shows as one card. */
private fun List<ChatItem>.withoutRepeatedWaits(): List<ChatItem> {
    val next = filterNot { it is ChatItem.Measurement }
    val dropped = next.zipWithNext().filter { (a, b) ->
        a is ChatItem.ToolCall && b is ChatItem.ToolCall && a.name == ToolNames.AGENTS_WAIT && b.name == ToolNames.AGENTS_WAIT && a.waitTimedOut() && a.waitIds() != null && a.waitIds() == b.waitIds()
    }.map { it.first.id }.toSet()
    return if (dropped.isEmpty()) this else filterNot { it.id in dropped }
}

/** [loaded] is false until the Session's first catch-up, so the empty state doesn't flash. */
data class ChatState(
    val agent: AgentInfo? = null,
    val sessions: List<SessionInfo> = emptyList(),
    val selected: SessionId? = null,
    /** The selected Session, for when it isn't in [sessions]. */
    val info: SessionInfo? = null,
    val items: List<ChatItem> = emptyList(),
    val loaded: Boolean = true,
    val hasOlder: Boolean = false,
    /** Where the loaded window starts, so paging past a window with nothing to show retries as it moves. */
    val olderFrom: Int = 0,
    val running: Boolean = false,
    val queued: List<QueuedMessage> = emptyList(),
    val canQueue: Boolean = false,
    val canSteer: Boolean = false,
    val completions: List<CompletionSource> = emptyList(),
    val settings: SessionSettings = SessionSettings(),
    /** The Agent's own settings, which unset [settings] follow. */
    val defaults: AgentSettings? = null,
    /** Discovered models from installed providers. */
    val models: ModelsCatalog = ModelsCatalog(),
    val attachments: List<PendingAttachment> = emptyList(),
    val unsent: String? = null,
    val readingAloud: String? = null,
    val sending: Boolean = false,
    /** What the Server and model can do in this Session; null until known, when nothing is disabled. */
    val capabilities: SessionCapabilities? = null,
    /** Voice chat and dictation; null when this Device can't do them. */
    val voice: VoiceChatState? = null,
    val dictation: DictationState? = null,
    /** The attachment open full screen. */
    val preview: AttachmentPreview? = null,
    /** Half-filled `ask_user` forms, as in [SessionState.answers]. */
    val answers: Map<InteractionId, Map<String, List<String>>> = emptyMap(),
    /** What the Session waits on: Approvals and forms for [respond][SessionViewModel.respond] and [answer][SessionViewModel.answer], or an external Agent's harness requests. */
    val pending: List<PendingInteraction> = emptyList(),
    /** The [pending] interactions that already have an answer waiting on their siblings; [requests] list them last. */
    val staged: Set<InteractionId> = emptySet(),
    /** An `mcp_login` Connect card's own sign-in, by interaction ID, as [connect][SessionViewModel.connect] drives it. */
    val connecting: Map<InteractionId, ConnectState> = emptyMap(),
    /** Names an external Agent's harness. */
    val harness: String? = null,
    /** The external Session's phase as its harness reports it; null when this Device can't see it. */
    val phase: ExecutionPhase? = null,
    /** Whether the harness can resume saved Sessions; null when this Device can't tell. */
    val resume: Boolean? = null,
    val resuming: Boolean = false,
    /** This Session's Sub-agents by child Session id, and the child each pending interaction came from. */
    val children: Map<SessionId, SubAgentState> = emptyMap(),
    val interactionChildren: Map<InteractionId, SessionId> = emptyMap(),
) {
    /** An external Agent's harness and readiness, which replace Kinuvo's model and Risk tolerance settings. */
    val external get() = agent?.external == true
    /** Why the open external Session can't continue as is; null while it can. */
    val ended get() = if (external && selected != null && capabilities?.chat?.reasonCode != "archived") SessionEnd.of(phase, capabilities?.chat, resume) else null
    val resumeOnSend get() = external && resumeOnSend(phase, capabilities)
    /** Everything the open Session waits on from the user, oldest first. */
    val requests get() = pendingRequests(items, pending, staged)
    /** The requests of an external Agent's harness, shown above its composer. */
    val prompts get() = if (external) requests.filterIsInstance<PendingRequest.External>().map { it.prompt } else emptyList()
    val policyTolerances get() = if (external) capabilities?.execution?.policyTolerances.orEmpty() else setOf("strict", "default", "relaxed", "full")
    val canStop get() = !external || capabilities?.execution?.cancel == true
    val skills get() = capabilities?.server.supports(ServerFeature.Skills)
    /** Why nothing can be sent, or null when chat works. */
    val chatBlocked get() = capabilities?.chat?.takeUnless { it.actionable || resumeOnSend }?.let { it.reason ?: "Chat is unavailable" }
    val photos get() = capabilities?.let { caps ->
        ATTACHMENT_MIME_TYPES.filter { it.startsWith("image/") }.map(caps::attachmentInput).let { types -> types.firstOrNull { it.actionable } ?: types.first() }
    }
    val files get() = capabilities?.let { caps ->
        ATTACHMENT_MIME_TYPES.map(caps::attachmentInput).let { types ->
            types.firstOrNull { it.actionable } ?: types.takeIf { t -> t.distinctBy { it.reason }.size == 1 }?.first() ?: CapabilityState.unsupported("Attachments can't be sent to this Session")
        }
    }
}

/**
 * [route] fills in as the Agent and Session resolve or a new Session is created. [data] is the Session as the
 * [SessionRepository] holds it; [errors] are this screen's failed requests.
 */
data class SessionState(
    val route: Route.Chat,
    val resolving: Boolean = true,
    /** The opened Session as it was resolved; its title stands in when the Session isn't in the sidebar, e.g. a Routine's. */
    val info: SessionInfo? = null,
    val data: SessionData? = null,
    val skills: List<SkillInfo> = emptyList(),
    val errors: List<String> = emptyList(),
    val readingAloud: String? = null,
    val sending: Boolean = false,
    /** The Session's settings, or those the next new Session starts with. */
    val settings: SessionSettings = SessionSettings(),
    val defaults: AgentSettings? = null,
    val models: ModelsCatalog = ModelsCatalog(),
    val attachments: List<PendingAttachment> = emptyList(),
    val downloads: Map<String, AttachmentData> = emptyMap(),
    /** The attachment open in the preview. */
    val preview: String? = null,
    /** The message being sent, shown until the Session's own copy of it arrives after [outgoingAfter]. */
    val outgoing: ChatItem.User? = null,
    val outgoingAfter: String? = null,
    /** Text of a message that failed to send, for the input to take back. */
    val unsent: String? = null,
    val capabilities: SessionCapabilities? = null,
    /** Half-filled `ask_user` forms by questions ID, then question ID, so they outlive the screen's layout. */
    val answers: Map<InteractionId, Map<String, List<String>>> = emptyMap(),
    /** An `mcp_login` Connect card's own sign-in, by interaction ID, as [connect][SessionViewModel.connect] drives it. */
    val connecting: Map<InteractionId, ConnectState> = emptyMap(),
    /** A shortcut asked for voice chat in this new Session, until it starts. */
    val voiceRequested: Boolean = false,
    /** An external Agent's Session as its harness runs it, with what it waits on. */
    val resuming: Boolean = false,
    /** The open Session's Agent, once the route resolves. */
    val agent: AgentInfo? = null,
    /** A message waiting for permission to reach its third-party model provider. */
    val aiConsent: AiConsentRequest? = null,
) {
    val pending get() = data?.live?.pending.orEmpty()
    /** The pending interactions whose answers are waiting on their siblings. */
    val staged get() = data?.live?.staged.orEmpty()
    val phase get() = data?.live?.executionPhase
    val loaded get() = !resolving && (route.sessionId == null || data?.loaded == true)
    val resumeOnSend get() = resumeOnSend(phase, capabilities)
    val queued get() = data?.live?.queued.orEmpty()
    val canQueue get() = capabilities?.queue == true && capabilities.chat.actionable && !sending
    val canSteer get() = capabilities?.steer == true && capabilities.chat.actionable && !sending
    val running get() = sending || resuming || data?.live?.running == true
    internal val echoed get() = outgoing == null || data?.items?.lastOrNull { it is ChatItem.User }?.id != outgoingAfter
    val items: List<ChatItem> get() = data?.items.orEmpty() + listOfNotNull(outgoing.takeUnless { echoed }) + errors.mapIndexed { i, e -> ChatItem.Error("error-$i", e) }
}

/** One Session screen: a view of the Session in the [SessionRepository], plus sending, stopping, Approvals and answers. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionViewModel(
    private val repo: SessionRepository, route: Route.Chat, private val consent: AiConsent? = null, private val reader: Synthesizer? = null,
    private val browser: OAuthBrowser? = null,
) : ViewModel() {
    private val client: KinuvoClient = requireNotNull(repo.connection.client) { "Not connected" }
    val state: StateFlow<SessionState>
        field = MutableStateFlow(SessionState(route))
    val connection: StateFlow<ConnectionState> = client.state
    private val route get() = state.value.route
    /** Settings changes and sends go one at a time, so a message runs with the settings picked before it. */
    private val ordered = Mutex()
    private var pendingSubmission: PendingSubmission? = null
    private val loadingAttachments = mutableSetOf<String>()
    private val connectJobs = mutableMapOf<InteractionId, Job>()
    private val connectPastes = mutableMapOf<InteractionId, CompletableDeferred<String>>()

    init {
        viewModelScope.launch {
            state.map { it.route }.distinctUntilChanged().collect { stopReading() }
        }
        repo.connection.bind(viewModelScope, client)
        // A Session cached on this Device opens before the Server is reached.
        if (route.agentId != null && route.sessionId in repo.state.value.sessions) state.update { it.copy(resolving = false) }
        viewModelScope.launch {
            state.map { it.route }.distinctUntilChanged()
                .flatMapLatest { r -> repo.state.map { it.sessions[r.sessionId] to it.skills[r.agentId].orEmpty() } }
                .distinctUntilChanged()
                .collect { (data, skills) -> state.update { it.copy(data = data, skills = skills).run { if (echoed) copy(outgoing = null) else this } } }
        }
        viewModelScope.launch {
            state.map { it.route.agentId }.distinctUntilChanged()
                .flatMapLatest { agent -> repo.connection.config.state.map { it[agent]?.details?.settings } }
                .distinctUntilChanged()
                .collect { defaults -> state.update { it.copy(defaults = defaults) } }
        }
        viewModelScope.launch {
            client.refreshes({ state.value.resolving }) { if (state.value.resolving) resolve() else refresh() }
        }
        viewModelScope.launch {
            combine(pendingNewChat, state.map { it.resolving }) { request, resolving -> request?.takeIf { it.slot == route.slot && !resolving } }
                .filterNotNull()
                .collect { request ->
                    pendingNewChat.value = null
                    if (request.voice) state.update { it.copy(voiceRequested = true) }
                    request.message?.let { send(it) }
                }
        }
        viewModelScope.launch {
            state.map { it.route to (it.settings to it.defaults) }.distinctUntilChanged()
                .collect { (route, settings) -> route.agentId?.let { loadCapabilities(it, route.sessionId, settings.first) } }
        }
        viewModelScope.launch {
            state.map { Triple(it.route.agentId, it.route.sessionId, it.phase) }.distinctUntilChanged()
                .collect { (agent, session, _) -> agent?.let { loadCapabilities(it, session, state.value.settings) } }
        }
        viewModelScope.launch {
            client.events(SessionOperations.CapabilitiesChanged).collect { route.agentId?.let { loadCapabilities(it, route.sessionId, state.value.settings) } }
        }
        viewModelScope.launch {
            client.events(SessionOperations.SessionChanged).collect { info ->
                if (info.id == route.sessionId && !ordered.isLocked) state.update { it.copy(info = info, settings = info.settings) }
            }
        }
    }

    private var readingGeneration = 0

    fun readAloud(itemId: String, text: String) {
        val engine = reader ?: return
        stopReading()
        val words = speakable(text).ifBlank { return }
        if (!DeviceAudio.acquire(engine, this)) return
        val epoch = ++readingGeneration
        state.update { it.copy(readingAloud = itemId) }
        fun failed(error: String) {
            if (readingGeneration != epoch) return
            stopReading()
            state.update { it.copy(errors = it.errors + error) }
        }
        fun speak() {
            if (readingGeneration != epoch) return
            try {
                engine.speak(words, { if (readingGeneration == epoch) stopReading() }, ::failed)
            } catch (e: Exception) { failed(e.message ?: "Read aloud failed") }
        }
        if (engine is ServerSpeech) engine.preparePlayback { error ->
            if (error == null) speak() else failed(error)
        } else speak()
    }

    fun stopReading() {
        readingGeneration++
        if (state.value.readingAloud == null) return
        state.update { it.copy(readingAloud = null) }
        // Device speech opens the microphone for echo cancellation, so release the audio, not just the voice.
        try { reader?.let { if (it is SpeechEngine) it.stop() else it.stopSpeaking() } } finally { reader?.let { DeviceAudio.release(it, this) } }
    }

    override fun onCleared() { stopReading() }

    fun voiceStarted() {
        stopReading()
        state.update { it.copy(voiceRequested = false) }
    }

    /** The screen is showing: keeps the Session cached and current. */
    fun shown() {
        if (repo.connection.client !== client) return
        if (!state.value.resolving) route.agentId?.let { repo.view(it, route.sessionId) }
    }

    /** Validates the saved route, falling back to the first Agent's latest Session. */
    private suspend fun resolve() = attempt {
        if (!state.value.resolving) return@attempt
        val requested = route
        val agents = client.call(AgentOperations.List, Unit)
        val requestedAgent = agents.firstOrNull { it.id == requested.agentId }
        val agent = requestedAgent ?: agents.firstOrNull()
        val session = when {
            agent == null -> null
            requestedAgent != null && requested.sessionId == null -> null
            requestedAgent != null && requested.sessionId != null && sessionExists(agent.id, requested.sessionId) -> requested.sessionId
            else -> client.call(SessionOperations.List, SessionsParams(agent.id, limit = 1)).sessions.firstOrNull()
                ?.also { info -> state.update { it.copy(info = info, settings = info.settings) } }?.id
        }
        state.update { it.copy(route = it.route.copy(agentId = agent?.id, sessionId = session), agent = agent, resolving = false) }
        agent?.takeUnless { it.external }?.id?.let(repo::loadSkills)
        loadModels()
        agent?.id?.let { repo.connection.config.loadDetails(it) }
    }

    private suspend fun loadAgent(id: AgentId) {
        if (state.value.agent?.id != id) client.call(AgentOperations.List, Unit).firstOrNull { it.id == id }?.let { info -> state.update { it.copy(agent = info) } }
    }

    /** Catches up on the open Session's info, e.g. settings another Device changed while this one was offline. */
    private suspend fun refresh() {
        route.agentId?.let { loadAgent(it) }
        loadModels()
        val agent = route.agentId ?: return
        repo.connection.config.loadDetails(agent)
        if (agent !in repo.state.value.skills && state.value.agent?.external != true) repo.loadSkills(agent)
        loadCapabilities(agent, route.sessionId, state.value.settings)
        val sessionId = route.sessionId ?: return
        val info = try { client.call(SessionOperations.Get, SessionParams(agent, sessionId)) }
        catch (e: KinuvoException.NotFound) { clearSession(sessionId); return }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return }
        if (info.id == route.sessionId && !ordered.isLocked) state.update { it.copy(info = info, settings = info.settings) }
    }

    private suspend fun loadCapabilities(agentId: AgentId, sessionId: SessionId?, settings: SessionSettings) {
        val defaults = state.value.defaults
        val capabilities = catching { client.call(SessionOperations.Capabilities, CapabilitiesParams(agentId, sessionId, settings)) }.getOrNull() ?: return
        state.update { if (it.route.agentId == agentId && it.route.sessionId == sessionId && it.settings == settings && it.defaults == defaults) it.copy(capabilities = capabilities) else it }
    }

    fun loadModels(refresh: Boolean = false) {
        viewModelScope.launch { attempt {
            val models = repo.connection.config.models(refresh)
            state.update { it.copy(models = models) }
        } }
    }

    /** Applies to the open Session from its next run, or to the Session the next message starts. */
    fun configure(settings: SessionSettings) {
        state.update { it.copy(settings = settings) }
        val agent = route.agentId ?: return
        val sessionId = route.sessionId ?: return
        viewModelScope.launch { attempt { ordered.withLock { apply(agent, sessionId, settings) } } }
    }

    private suspend fun apply(agentId: AgentId, sessionId: SessionId, settings: SessionSettings) {
        val info = client.call(SessionOperations.Configure, ConfigureSessionParams(agentId, sessionId, settings))
        // A newer pick may be waiting; it wins.
        state.update { if (it.settings == settings) it.copy(settings = info.settings) else it }
    }

    /** Renames the open Session; blank goes back to its first message. */
    fun rename(title: String) = update(title = title)

    fun favorite(favorite: Boolean) = update(favorite = favorite)

    private fun update(title: String? = null, favorite: Boolean? = null) {
        val agent = route.agentId ?: return
        val sessionId = route.sessionId ?: return
        viewModelScope.launch { attempt {
            val info = repo.update(agent, sessionId, title, favorite)
            state.update { if (it.route.sessionId == info.id) it.copy(info = info) else it }
        } }
    }

    private suspend fun sessionExists(agentId: AgentId, sessionId: SessionId): Boolean = try {
        val info = client.call(SessionOperations.Get, SessionParams(agentId, sessionId))
        state.update { it.copy(info = info, settings = info.settings) }
        true
    } catch (e: KinuvoException.NotFound) {
        clearSession(sessionId)
        false
    }

    private fun clearSession(sessionId: SessionId) {
        if (route.sessionId != sessionId) return
        repo.leaveView()
        state.update { it.copy(route = it.route.copy(sessionId = null), info = null, data = null, settings = SessionSettings()) }
    }

    /** [voice] marks [text] as transcribed from voice chat, so the reply suits being read aloud. */
    fun send(text: String, voice: Boolean = false, action: SurfaceAction? = null, delivery: SendDelivery = SendDelivery.Turn) { send(text, voice, action, delivery, asked = false) }

    /** False when the Session can't take the message now. */
    private fun send(text: String, voice: Boolean, action: SurfaceAction?, delivery: SendDelivery, asked: Boolean): Boolean {
        val agent = route.agentId ?: return false
        val pending = state.value.attachments
        val current = state.value
        if ((text.isBlank() && pending.isEmpty()) || current.sending) return false
        if (current.running && delivery == SendDelivery.Turn) return false
        if (delivery == SendDelivery.Queue && !current.canQueue) return false
        if (delivery == SendDelivery.Steer && !current.canSteer) return false
        if (current.capabilities?.chat?.actionable == false && !current.resumeOnSend) return false
        if (consent != null && !asked) {
            // A cached Session opens before its Agent and settings are known, which decide what to ask about.
            val external = current.agent?.external == true
            val defaults = repo.connection.config.state.value[agent]?.details?.settings
            if (current.agent == null || (route.sessionId != null && current.info == null) || (!external && defaults == null)) {
                state.update { it.copy(sending = true, unsent = null) }
                viewModelScope.launch {
                    val failure = catching { repo.connection.run { loadForConsent(agent) } }.exceptionOrNull()
                    state.update { it.copy(sending = false) }
                    if (failure == null) resend(text, voice, action, delivery, asked = false)
                    else state.update { it.copy(unsent = text, errors = it.errors + listOfNotNull((failure as? Exception)?.report())) }
                }
                return true
            }
            val provider = consentId(current.agent, current.settings.provider ?: defaults?.provider.orEmpty())
            if (consent.needed(provider)) {
                state.update { it.copy(aiConsent = AiConsentRequest(provider, text, voice, action, delivery), unsent = null) }
                return true
            }
        }
        val submission = pendingSubmission?.takeIf { it.text == text && it.attachments == pending.map { a -> a.id } && it.voice == voice && it.action == action && it.delivery == delivery }
            ?: PendingSubmission(Uuid.random().toString(), text, pending.map { it.id }, voice, action, delivery)
        pendingSubmission = submission
        state.update { s ->
            s.copy(
                sending = true, attachments = emptyList(), unsent = null,
                outgoing = if (delivery == SendDelivery.Turn) ChatItem.User("user-${submission.id}", text, attachments = pending.map { it.attachment.copy(id = it.id) }, voice = voice, action = action) else null,
                outgoingAfter = s.data?.items?.lastOrNull { it is ChatItem.User }?.id,
                downloads = s.downloads + pending.associate { it.id to AttachmentData(it.attachment, it.upload.base64) },
            )
        }
        val uploads = mutableMapOf<String, Attachment>()
        viewModelScope.launch {
            try { repo.connection.run { ordered.withLock { sendNow(agent, text, pending, uploads, voice, submission.id, action, delivery) } } }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                state.update { it.copy(errors = it.errors + listOfNotNull(e.report()), outgoing = null, unsent = text, attachments = pending.map { p -> p.copy(uploaded = uploads[p.id] ?: p.uploaded) } + it.attachments) }
            }
            state.update { it.copy(sending = false) }
        }
        return true
    }

    /** Sends a message the input already gave up, putting it back if the Session can't take it any more. */
    private fun resend(text: String, voice: Boolean, action: SurfaceAction?, delivery: SendDelivery, asked: Boolean) {
        if (!send(text, voice, action, delivery, asked)) state.update { it.copy(unsent = text) }
    }

    private suspend fun loadForConsent(agent: AgentId) {
        loadAgent(agent)
        checkNotNull(state.value.agent) { "This Agent is no longer on the Server" }
        val sessionId = route.sessionId
        if (sessionId != null && state.value.info == null) sessionExists(agent, sessionId)
        val config = repo.connection.config
        if (state.value.agent?.external == true || config.state.value[agent]?.details != null) return
        config.loadDetails(agent).join()
        checkNotNull(config.state.value[agent]?.details) { "Couldn't load this Agent's settings. Try again." }
    }

    /** The open Session's Agent and ID, starting the Session if it's new; null with no Agent. */
    suspend fun liveSession(): Pair<AgentId, SessionId>? {
        val agent = route.agentId ?: return null
        return repo.connection.run { ordered.withLock { agent to sessionFor(agent) } }
    }

    private suspend fun sessionFor(agent: AgentId): SessionId = route.sessionId ?: repo.createSession(agent).let { info ->
        val id = info.id
        // Set first, so a pick made while these settings save queues up behind this send instead of being dropped.
        state.update { it.copy(route = it.route.copy(sessionId = id), info = it.info?.takeIf { i -> i.id == id } ?: info) }
        state.value.settings.takeIf { it != SessionSettings() }?.let { apply(agent, id, it) }
        repo.view(agent, id)
        id
    }

    /** Answers [SessionState.aiConsent]: allowing remembers its provider and sends the message; declining puts it back in the input. */
    fun answerAiConsent(allow: Boolean) {
        val request = state.value.aiConsent ?: return
        state.update { it.copy(aiConsent = null, unsent = if (allow) it.unsent else request.text) }
        if (allow) { consent?.grant(request.provider); resend(request.text, request.voice, request.action, request.delivery, asked = true) }
    }

    private suspend fun sendNow(agent: AgentId, text: String, pending: List<PendingAttachment>, uploads: MutableMap<String, Attachment>, voice: Boolean, submissionId: String, action: SurfaceAction?, delivery: SendDelivery) {
        val discovery = route.sessionId == null && !voice && action == null && delivery == SendDelivery.Turn
        val sessionId = sessionFor(agent)
        if (state.value.resumeOnSend) {
            state.update { it.copy(resuming = true) }
            try {
                repo.resume(sessionId)
                loadCapabilities(agent, sessionId, state.value.settings)
            } finally { state.update { it.copy(resuming = false) } }
        }
        val uploaded = pending.map { draft ->
            (draft.uploaded ?: client.call(AttachmentOperations.Upload, draft.upload).also { a ->
                uploads[draft.id] = a
                state.update { it.copy(downloads = it.downloads + (a.id to AttachmentData(a, draft.upload.base64))) }
            })
        }
        repo.send(agent, sessionId, text, uploaded.map { it.id }, voice, submissionId, action, delivery, discovery = discovery)
        pendingSubmission = null
    }

    fun addAttachments(files: List<UploadAttachmentParams>, error: String? = null) {
        if (error != null) { attachmentError(error); return }
        if ((state.value.running && !state.value.canQueue && !state.value.canSteer) || files.isEmpty()) return
        val pending = files.map { PendingAttachment(Uuid.random().toString(), it) }
        val all = state.value.attachments + pending
        val issue = when {
            all.size > MAX_ATTACHMENTS -> "Attach up to 4 files"
            pending.any { attachmentMimeType(it.upload.name) == null } -> "This file type isn't supported"
            else -> pending.firstNotNullOfOrNull { p ->
                state.value.capabilities?.attachmentInput(p.attachment.mimeType)?.takeUnless { it.actionable }?.let { it.reason ?: "This attachment is unavailable" }
            }
        } ?: when {
            pending.any { it.attachment.size == 0 } -> "Empty files cannot be attached"
            pending.any { it.attachment.size > MAX_ATTACHMENT_BYTES } -> "Files must be 10 MB or smaller"
            pending.any { attachmentInput(it.attachment.mimeType) == "text" && it.attachment.size > MAX_TEXT_ATTACHMENT_BYTES } && state.value.capabilities?.stagesLargeText != true -> "Text files must be 256 KB or smaller"
            all.sumOf { it.attachment.size } > MAX_ATTACHMENT_TOTAL_BYTES -> "Attachments must total 20 MB or less"
            else -> null
        }
        if (issue != null) attachmentError(issue) else state.update { it.copy(attachments = all) }
    }

    fun removeAttachment(id: String) {
        if (!state.value.running) state.update { it.copy(attachments = it.attachments.filterNot { a -> a.id == id }) }
    }

    fun attachmentError(message: String) = state.update { it.copy(errors = it.errors + message) }

    fun loadAttachment(id: String) {
        if (id in state.value.downloads || !loadingAttachments.add(id)) return
        viewModelScope.launch {
            try { attempt {
                val data = client.call(AttachmentOperations.Get, AttachmentRef(id))
                state.update { it.copy(downloads = (it.downloads + (id to data)).entries.toList().takeLast(8).associate { e -> e.toPair() }) }
            } } finally { loadingAttachments -= id }
        }
    }

    fun preview(id: String?) {
        state.update { it.copy(preview = id) }
        if (id != null && state.value.attachments.none { it.id == id }) loadAttachment(id)
    }

    /** Shows an image that isn't a Session attachment, such as one in Markdown, in the same previewer. */
    fun previewImage(data: AttachmentData) {
        state.update { it.copy(downloads = (it.downloads + (data.attachment.id to data)).entries.toList().takeLast(8).associate { e -> e.toPair() }, preview = data.attachment.id) }
    }

    fun saveAttachment(id: String, save: (AttachmentData) -> Unit) {
        viewModelScope.launch { attempt { save(state.value.downloads[id] ?: client.call(AttachmentOperations.Get, AttachmentRef(id))) } }
    }

    fun loadOlder() {
        if (repo.connection.client !== client) return
        route.sessionId?.let(repo::loadOlder)
    }

    /** Answers the Approval [id] that a card shows, not whichever one is first. */
    fun respond(id: InteractionId, decision: ApprovalDecision) {
        val sessionId = route.sessionId ?: return
        if (id in state.value.staged || state.value.pending.none { it.id == id && it is PendingInteraction.Approval }) return
        viewModelScope.launch { attempt { repo.respond(sessionId, id, InteractionAnswer.Approval(decision)) } }
    }

    fun reviewReflection(proposalId: String, approve: Boolean, note: String? = null) {
        val sessionId = route.sessionId ?: return
        val agentId = route.agentId ?: return
        viewModelScope.launch { attempt {
            client.call(SessionOperations.ReviewReflection, ReviewReflectionParams(agentId, sessionId, proposalId, approve, note?.trim()?.takeIf { it.isNotEmpty() }))
            if (approve) repo.loadSkills(agentId)
        } }
    }

    /** The HTML of the MCP App that tool call [callId] shows. */
    suspend fun appResource(callId: ToolCallId): McpAppResource {
        val ref = checkNotNull(state.value.items.filterIsInstance<ChatItem.ToolCall>().last { it.callId == callId }.app)
        return repo.connection.mcpApps.resource(ref, appRequest(callId))
    }

    /** Runs [name] on the MCP server of the app that [callId] shows, for that app. */
    suspend fun appCallTool(callId: ToolCallId, name: String, arguments: JsonObject): JsonObject =
        repo.connection.mcpApps.callTool(appRequest(callId), name, arguments)

    private fun appRequest(callId: ToolCallId) = McpAppRequest(checkNotNull(route.agentId), checkNotNull(route.sessionId), callId)

    /** Keeps [value] as the answer to [questionId] in the `ask_user` form [questionsId] until it's sent. */
    fun editAnswer(questionsId: InteractionId, questionId: String, value: List<String>) =
        state.update { it.copy(answers = it.answers + (questionsId to it.answers[questionsId].orEmpty() + (questionId to value))) }

    /** Sends the `ask_user` form [id]'s [answers]; null skips it. */
    fun answer(id: InteractionId, answers: Map<String, List<String>>?) {
        val sessionId = route.sessionId ?: return
        if (id in state.value.staged || state.value.pending.none { it.id == id && it is PendingInteraction.Questions }) return
        viewModelScope.launch { attempt {
            repo.respond(sessionId, id, InteractionAnswer.Questions(answers))
            state.update { it.copy(answers = it.answers - id) }
        } }
    }

    /** Runs this Connect card's own OAuth sign-in, then answers [interaction] once it finishes. */
    fun connect(interaction: PendingInteraction.Connect) {
        val sessionId = route.sessionId ?: return
        connectJobs[interaction.id]?.cancel()
        connectJobs[interaction.id] = viewModelScope.launch {
            val browser = browser ?: run {
                state.update { it.copy(connecting = it.connecting + (interaction.id to ConnectState.Failed(null, "Connecting isn't available on this Device"))) }
                return@launch
            }
            val paste = CompletableDeferred<String>()
            connectPastes[interaction.id] = paste
            try {
                runMcpSignIn(repo.connection.config, browser, interaction.agentId, interaction.server, interaction.scope,
                    changed = { value -> state.update { it.copy(connecting = it.connecting + (interaction.id to value)) } }, paste = paste::await)
                respondConnect(sessionId, interaction.id, connected = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val last = state.value.connecting[interaction.id]
                val url = (last as? ConnectState.SigningIn)?.url ?: (last as? ConnectState.AwaitingPaste)?.url
                state.update { it.copy(connecting = it.connecting + (interaction.id to ConnectState.Failed(url, e.userMessage))) }
            } finally {
                connectPastes.remove(interaction.id)
            }
        }
    }

    /** Finishes a Connect card's sign-in with the address the browser ended on, when it couldn't come back on its own. */
    fun completeConnect(interaction: PendingInteraction.Connect, pastedUrl: String) {
        if (connectPastes[interaction.id]?.complete(pastedUrl) == true) return
        val sessionId = route.sessionId ?: return
        connectJobs[interaction.id]?.cancel()
        connectJobs[interaction.id] = viewModelScope.launch {
            try {
                repo.connection.config.completeMcpLogin(interaction.agentId, pastedCallback(pastedUrl))
                respondConnect(sessionId, interaction.id, connected = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.update { it.copy(connecting = it.connecting + (interaction.id to ConnectState.Failed(null, e.userMessage))) }
            }
        }
    }

    /** Declines a Connect card without signing in. */
    fun skipConnect(interaction: PendingInteraction.Connect) {
        connectJobs[interaction.id]?.cancel()
        val sessionId = route.sessionId ?: return
        viewModelScope.launch { respondConnect(sessionId, interaction.id, connected = false) }
    }

    private suspend fun respondConnect(sessionId: SessionId, id: InteractionId, connected: Boolean) = attempt {
        if (!repo.respond(sessionId, id, InteractionAnswer.Connect(connected))) state.update { it.copy(errors = it.errors + "Already answered, or the Agent stopped waiting.") }
        else state.update { it.copy(connecting = it.connecting - id) }
    }

    /** Asks the harness to reopen the open external Session after its process ended; the Server says why when it can't. */
    fun resumeExternal() {
        val sessionId = route.sessionId ?: return
        if (state.value.resuming || state.value.capabilities?.execution?.resume != true || state.value.capabilities?.chat?.reasonCode == "archived") return
        state.update { it.copy(resuming = true) }
        viewModelScope.launch {
            try {
                attempt {
                    repo.resume(sessionId)
                    route.agentId?.let { loadCapabilities(it, sessionId, state.value.settings) }
                }
            } finally { state.update { it.copy(resuming = false) } }
        }
    }

    /** Ends the open external Session's harness process, stopping any turn; its transcript stays. */
    fun closeExternal() {
        if (state.value.capabilities?.chat?.reasonCode == "archived") return
        val sessionId = route.sessionId ?: return
        viewModelScope.launch { attempt {
            repo.close(sessionId)
            route.agentId?.let { loadCapabilities(it, sessionId, state.value.settings) }
        } }
    }

    /** Answers the harness's request [prompt]; the first Device to answer wins. */
    fun answerExternal(prompt: PendingInteraction, answer: InteractionAnswer) {
        val sessionId = route.sessionId ?: return
        viewModelScope.launch { attempt {
            if (!repo.respond(sessionId, prompt.id, answer)) state.update { it.copy(errors = it.errors + "Already answered, or the harness stopped waiting.") }
            else state.update { it.copy(answers = it.answers - prompt.id) }
        } }
    }

    /** Checks the external Agent's harness again, e.g. after signing in to it. */
    fun checkHarness(connectionId: String) {
        viewModelScope.launch { attempt { repo.connection.harnesses.check(connectionId) } }
    }

    fun cancelQueued(id: String) {
        val agent = route.agentId ?: return
        val session = route.sessionId ?: return
        viewModelScope.launch { attempt { client.call(ChatOperations.CancelQueued, CancelQueuedParams(agent, session, id)) } }
    }

    fun stop() {
        if (state.value.capabilities?.execution?.cancel == false) return
        val sessionId = route.sessionId ?: return
        viewModelScope.launch { attempt { repo.stop(sessionId) } }
    }

    private suspend fun attempt(block: suspend () -> Unit) {
        try {
            repo.connection.run { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            state.update { it.copy(errors = it.errors + listOfNotNull(e.report())) }
        }
    }

    /** What to show for a failed request; none when the connection dropped, which the connection banner shows. */
    private fun Exception.report() = takeUnless { it is DisconnectedException }?.let { message ?: toString() }
}

private data class PendingSubmission(val id: String, val text: String, val attachments: List<String>, val voice: Boolean, val action: SurfaceAction?, val delivery: SendDelivery)

/** How the Server and each harness start the output of a call the user or their rules refused. */
private val Refusals = listOf("The user denied", "Denied", "Not approved", "Kinuvo did not approve", "Blocked by the Deny rule")
