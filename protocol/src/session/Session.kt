package kinuvo.protocol.session

import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.workflow.WorkflowRef
import kinuvo.protocol.team.TeamId
import kinuvo.protocol.mcp.McpAppRef
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.reflection.ReflectionResult
import kinuvo.protocol.routine.Routine
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.surface.SurfaceAction
import kinuvo.protocol.usage.RequestMetrics
import kinuvo.protocol.agent.AgentId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.modules.SerializersModule

@Serializable
data class SessionInfo(
    val id: SessionId,
    val agentId: AgentId,
    val title: String,
    val status: SessionStatus = SessionStatus.Idle,
    /** The Routine that started this Session; null for Sessions the user started. */
    val routine: RoutineRef? = null,
    val settings: SessionSettings = SessionSettings(),
    /** Whether a Routine's run reported to the user, or the user joined in. */
    val answered: Boolean = false,
    /** The Task this Session is a run of; null for other Sessions. */
    val task: String? = null,
    /** Listed under Favorites in the sidebar. */
    val favorite: Boolean = false,
    /** Epoch milliseconds, absent for legacy Sessions with no known creation time. */
    val createdAt: Long? = null,
    /** Frozen migration ordinal, in the original newest-first order. */
    val legacyOrder: Long? = null,
    val parent: SessionParent? = null,
    val hidden: Boolean = false,
    val teamId: TeamId? = null,
    /** The user has set this Session aside in the inbox. */
    val settled: Boolean = false,
    /** The Session has a reply the user has yet to see. */
    val unread: Boolean = false,
    val workflow: WorkflowRef? = null,
) {
    /** The user's own Sessions and Workflow Sessions (made only when a step needs the user), and a Routine's once answered or waiting. */
    val inChats: Boolean get() = !hidden && parent == null && teamId == null && (routine == null || answered || status == SessionStatus.Waiting)
}

/** A Task run's prompt: this first line, then the Task's details. */
fun taskPrompt(id: String, title: String) = "[Task $id] $title"

/** The Task ID and title a Task run's prompt starts with, or null for other messages. */
fun parseTaskPrompt(text: String): Pair<String, String>? =
    TASK_PROMPT.find(text)?.let { it.groupValues[1] to it.groupValues[2].trim() }

private val TASK_PROMPT = Regex("""^\[Task ([^\]]+)\] ([^\n]*)""")

/**
 * A Session's own model, reasoning effort, risk tolerance and Harness connection; null fields follow the Agent's.
 * [harnessOptions] holds harness option choices by connection id, then option id.
 */
@Serializable
data class SessionSettings(val model: String? = null, val reasoning: String? = null, val approvals: String? = null, val provider: String? = null, val connectionId: String? = null, val harnessOptions: Map<String, Map<String, String>> = emptyMap(), val policyCeiling: PolicyCeiling? = null)

/** [Waiting]: a run is paused on an Approval or an `ask_user` form. */
@Serializable
enum class SessionStatus { Idle, Running, Waiting }

/** One page of an Agent's Sessions, newest first. Continue bounded [favorites] with [SessionsParams.favoritesOnly] after [favoritesNextBefore]. */
@Serializable
data class SessionPage(val sessions: List<SessionInfo>, val hasMore: Boolean, val favorites: List<SessionInfo> = emptyList(), val settledCount: Int = 0, val favoritesNextBefore: SessionId? = null) {
    /** This page after a [SessionOperations.Sessions] delta. */
    fun apply(changes: List<SessionPageChange>): SessionPage = changes.fold(this) { page, change ->
        when (change) {
            is SessionPageChange.Put -> page.copy(sessions = page.sessions.filter { it.id != change.session.id }.toMutableList().apply { add(change.index.coerceAtMost(size), change.session) })
            is SessionPageChange.Remove -> page.copy(sessions = page.sessions.filter { it.id != change.id })
            is SessionPageChange.Summary -> page.copy(sessions = page.sessions.take(change.size), hasMore = change.hasMore, settledCount = change.settledCount)
            is SessionPageChange.Favorites -> page.copy(favorites = change.favorites, favoritesNextBefore = change.nextBefore)
        }
    }

    /** The changes that turn this page into [next], so `apply(diff(next)) == next`; null when they are equal. */
    fun diff(next: SessionPage): List<SessionPageChange>? {
        if (next == this) return null
        val kept = next.sessions.map { it.id }.toSet()
        val changes = mutableListOf<SessionPageChange>()
        val working = sessions.filter { it.id in kept }.toMutableList()
        sessions.filter { it.id !in kept }.forEach { changes += SessionPageChange.Remove(it.id) }
        next.sessions.forEachIndexed { index, session ->
            if (working.getOrNull(index) != session) {
                changes += SessionPageChange.Put(session, index)
                working.removeAll { it.id == session.id }
                working.add(index.coerceAtMost(working.size), session)
            }
        }
        if (working.size != next.sessions.size || hasMore != next.hasMore || settledCount != next.settledCount) changes += SessionPageChange.Summary(next.sessions.size, next.hasMore, next.settledCount)
        if (favorites != next.favorites || favoritesNextBefore != next.favoritesNextBefore) changes += SessionPageChange.Favorites(next.favorites, next.favoritesNextBefore)
        return changes
    }
}

/** One step of a [SessionOperations.Sessions] delta. */
@Serializable
sealed interface SessionPageChange {
    /** Puts [session] at [index], moving it if it was elsewhere on the page. */
    @Serializable @SerialName("put") data class Put(val session: SessionInfo, val index: Int) : SessionPageChange
    /** A Session left the page: deleted, hidden, or no longer among the chats. */
    @Serializable @SerialName("remove") data class Remove(val id: SessionId) : SessionPageChange
    /** The page keeps its first [size] Sessions, with these aggregates. */
    @Serializable @SerialName("summary") data class Summary(val size: Int, val hasMore: Boolean, val settledCount: Int) : SessionPageChange
    @Serializable @SerialName("favorites") data class Favorites(val favorites: List<SessionInfo>, val nextBefore: SessionId? = null) : SessionPageChange
}

@Serializable
data class VoiceTurn(val user: Boolean, val text: String)

/** One line of a Session transcript. */
@Serializable
sealed interface SessionEntry {
    /** Epoch milliseconds when written; absent in legacy transcripts. */
    val writtenAt: Long?

    @Serializable @SerialName("voice_call")
    data class VoiceCall(val id: String, val turns: List<VoiceTurn>, val startedAt: Long, val durationMillis: Long, override val writtenAt: Long? = null) : SessionEntry

    @Serializable @SerialName("notice")
    data class Notice(val id: String, val code: String, val message: String, val draft: List<SessionEntry> = emptyList(), override val writtenAt: Long? = null, val child: SubAgentState? = null) : SessionEntry

    @Serializable @SerialName("context_break")
    data class ContextBreak(override val writtenAt: Long? = null) : SessionEntry

    /**
     * A harness switch and the context handed to [toConnectionId]: [itemCount] items from seq [fromSeq] to [toSeq],
     * [omittedCount] left out. [resumed] when its native session resumed; [fallbackReason] when resume failed.
     */
    @Serializable @SerialName("context_handoff")
    data class ContextHandoff(
        val id: String,
        val toConnectionId: String,
        val toHarnessName: String,
        val resumed: Boolean,
        val itemCount: Int,
        val fromSeq: Int? = null,
        val toSeq: Int? = null,
        val omittedCount: Int = 0,
        val fallbackReason: String? = null,
        override val writtenAt: Long? = null,
    ) : SessionEntry

    /**
     * An entry of a type this build doesn't know, written by a newer Server: [raw] is the whole object, `type` included,
     * written back unchanged so a rewrite or relay keeps it. Ignored everywhere else. A new entry type ships only after
     * readers that tolerate it. Not @Serializable: [SessionEntryModule] reads and writes it.
     */
    data class Unknown(val raw: JsonObject) : SessionEntry {
        val kind: String get() = raw.getValue("type").jsonPrimitive.content
        override val writtenAt: Long? get() = (raw["writtenAt"] as? JsonPrimitive)?.longOrNull
    }

    /**
     * A run began on [connectionId]: [kind] is what started it (user, routine, wake, ...), [nativeRef] the external
     * harness's session id, [instructionsHash] a digest of the instructions it ran with.
     */
    @Serializable @SerialName("run_started")
    data class RunStarted(val runId: String, val kind: String, val connectionId: String, val nativeRef: String? = null, val model: String? = null, val instructionsHash: String? = null, override val writtenAt: Long? = null) : SessionEntry

    @Serializable @SerialName("run_ended")
    data class RunEnded(val runId: String, val outcome: RunEndOutcome, val usage: RunUsage? = null, val nativeRef: String? = null, override val writtenAt: Long? = null) : SessionEntry

    /**
     * An Approval or question was answered: [authority] says who decided, Kinuvo's policy or the harness's own prompt. [decision] is the harness's
     * own word for it, e.g. an ACP option id; [kind] is the same choice for every harness, absent for a question and in older logs.
     */
    @Serializable @SerialName("interaction_resolved")
    data class InteractionResolved(val requestId: String, val summary: String, val decision: String, val answeredBy: String? = null, val authority: InteractionAuthority = InteractionAuthority.Kinuvo, val toolCallId: String? = null, override val writtenAt: Long? = null, val kind: DecisionKind? = null) : SessionEntry

    /** Stands where entries were dropped, so positions never repeat. */
    @Serializable @SerialName("discarded")
    data class Discarded(override val writtenAt: Long? = null) : SessionEntry

    /** Instructions frozen at Session start (Identity, Soul, Memory, User Notes). */
    @Serializable @SerialName("started")
    data class Started(val instructions: String, val routine: RoutineRef? = null, override val writtenAt: Long? = null) : SessionEntry

    @Serializable @SerialName("context")
    data class Context(val content: String, override val writtenAt: Long? = null) : SessionEntry

    @Serializable @SerialName("measurement")
    data class Measurement(val metrics: RequestMetrics, override val writtenAt: Long? = null) : SessionEntry

    /** [routine] is set when a Routine sent [text] on its schedule; [voice] when [text] was transcribed from voice chat. */
    @Serializable @SerialName("user")
    data class UserMessage(val text: String, val routine: RoutineRef? = null, val attachments: List<Attachment> = emptyList(), val voice: Boolean = false, val submissionId: String? = null, override val writtenAt: Long? = null, val action: SurfaceAction? = null, val inputs: List<MessageInput> = emptyList()) : SessionEntry

    /** [messageId] matches the run's streamed events, so clients keep one item from live text to saved message. */
    @Serializable @SerialName("assistant")
    data class AssistantMessage(val text: String, val messageId: String? = null, override val writtenAt: Long? = null) : SessionEntry

    /** Reasoning summary; [encrypted] is replayed to the model so it keeps its reasoning across turns. */
    @Serializable @SerialName("reasoning")
    data class Reasoning(val text: String, val id: String? = null, val encrypted: String? = null, val messageId: String? = null, override val writtenAt: Long? = null) : SessionEntry

    @Serializable @SerialName("tool_call")
    data class ToolCall(val id: ToolCallId, val name: String, val args: String, val identity: ToolIdentity? = null, override val writtenAt: Long? = null, val parent: ToolCallId? = null, val kind: ToolKind? = null, val files: List<String> = emptyList()) : SessionEntry

    /** The compressed model history; earlier transcript entries remain available to clients. */
    @Serializable @SerialName("compaction")
    data class Compaction(val summary: String = "", val history: List<SessionEntry> = emptyList(), override val writtenAt: Long? = null) : SessionEntry

    /** A background Reflection's result; it isn't part of the model's conversation. */
    @Serializable @SerialName("reflection")
    data class Reflection(val id: String, val at: Long, val result: ReflectionResult, override val writtenAt: Long? = null) : SessionEntry

    @Serializable @SerialName("reflection_review")
    data class ReflectionReview(val proposalId: String, val approved: Boolean, val note: String? = null, val result: ReflectionResult? = null, override val writtenAt: Long? = null) : SessionEntry

    /** A Skill loaded into the Session by the user (`/name`) or carried over by Compaction. */
    @Serializable @SerialName("activation")
    data class Activation(val name: String, val content: String, override val writtenAt: Long? = null) : SessionEntry

    /** Sub-agent wakes use tool = agents_spawn, with one [children] item per completed child turn. */
    @Serializable @SerialName("tool_report")
    data class ToolReport(
        val tool: String,
        val callId: ToolCallId?,
        val content: String,
        override val writtenAt: Long? = null,
        val children: List<SubAgentCompletion> = emptyList(),
    ) : SessionEntry

    /** The Session's settings from here on; the model doesn't see it. */
    @Serializable @SerialName("settings")
    data class Settings(val settings: SessionSettings, override val writtenAt: Long? = null) : SessionEntry

    /** The user's name for the Session (null: from its first message) and whether it's a favorite, from here on; the model doesn't see it. */
    @Serializable @SerialName("details")
    data class Details(val title: String? = null, val favorite: Boolean = false, override val writtenAt: Long? = null, val parent: SessionParent? = null, val hidden: Boolean = false, val teamId: TeamId? = null, val settled: Boolean = false, val unread: Boolean = false, val workflow: WorkflowRef? = null) : SessionEntry

    /** How a Routine's run ended: [report] when it has [summary] for the user, else nothing was new; the model doesn't see it. */
    @Serializable @SerialName("outcome")
    data class Outcome(val report: Boolean, val summary: String = "", override val writtenAt: Long? = null) : SessionEntry

    /** [attachments] are files the tool shows the model, e.g. an image from a note. */
    @Serializable @SerialName("tool_result")
    data class ToolResult(val id: ToolCallId, val name: String, val output: String, val isError: Boolean = false, val attachments: List<Attachment> = emptyList(), val identity: ToolIdentity? = null, override val writtenAt: Long? = null, val app: McpAppRef? = null, val appResult: JsonObject? = null, val parent: ToolCallId? = null, val kind: ToolKind? = null, val exitCode: Int? = null, val files: List<String> = emptyList()) : SessionEntry
}

/** Shared by persisted listings and clients; legacy UUIDs carry no creation time. */
object SessionOrder : Comparator<SessionInfo> {
    private val order = compareByDescending<SessionInfo> { it.createdAt != null }
        .thenByDescending { it.createdAt }
        .thenBy { it.legacyOrder ?: Long.MAX_VALUE }
        .thenBy { it.id.value }

    override fun compare(a: SessionInfo, b: SessionInfo): Int = order.compare(a, b)
}

/** Type is part of identity: a tool call and its result deliberately share a tool ID. */
@Serializable
data class SessionEntryIdentity(val type: String, val id: String)

fun SessionEntry.identity(): SessionEntryIdentity? = when (this) {
    is SessionEntry.VoiceCall -> SessionEntryIdentity("voice_call", id)
    is SessionEntry.UserMessage -> submissionId?.let { SessionEntryIdentity("user", it) }
    is SessionEntry.AssistantMessage -> messageId?.let { SessionEntryIdentity("assistant", it) }
    is SessionEntry.Reasoning -> (messageId ?: id)?.let { SessionEntryIdentity("reasoning", it) }
    is SessionEntry.ToolCall -> SessionEntryIdentity("tool_call", id.value)
    is SessionEntry.ToolResult -> SessionEntryIdentity("tool_result", id.value)
    is SessionEntry.Notice -> SessionEntryIdentity("notice", id)
    is SessionEntry.ContextHandoff -> SessionEntryIdentity("context_handoff", id)
    is SessionEntry.RunStarted -> SessionEntryIdentity("run_started", runId)
    is SessionEntry.RunEnded -> SessionEntryIdentity("run_ended", runId)
    is SessionEntry.ToolReport -> children.firstOrNull()?.let { SessionEntryIdentity("sub_agent_report", "${it.sessionId.value}:${it.turnId ?: it.callId.value}") }
    else -> null
}

fun SessionEntry.withWrittenAt(at: Long?): SessionEntry = when (this) {
    is SessionEntry.ContextBreak -> copy(writtenAt = at)
    is SessionEntry.ContextHandoff -> copy(writtenAt = at)
    is SessionEntry.RunStarted -> copy(writtenAt = at)
    is SessionEntry.RunEnded -> copy(writtenAt = at)
    is SessionEntry.InteractionResolved -> copy(writtenAt = at)
    is SessionEntry.Discarded -> copy(writtenAt = at)
    is SessionEntry.Unknown -> copy(raw = JsonObject(if (at == null) raw - "writtenAt" else raw + ("writtenAt" to JsonPrimitive(at))))
    is SessionEntry.VoiceCall -> copy(writtenAt = at)
    is SessionEntry.Notice -> copy(writtenAt = at)
    is SessionEntry.Started -> copy(writtenAt = at)
    is SessionEntry.Context -> copy(writtenAt = at)
    is SessionEntry.Measurement -> copy(writtenAt = at)
    is SessionEntry.UserMessage -> copy(writtenAt = at)
    is SessionEntry.AssistantMessage -> copy(writtenAt = at)
    is SessionEntry.Reasoning -> copy(writtenAt = at)
    is SessionEntry.ToolCall -> copy(writtenAt = at)
    is SessionEntry.Compaction -> copy(writtenAt = at)
    is SessionEntry.Reflection -> copy(writtenAt = at)
    is SessionEntry.ReflectionReview -> copy(writtenAt = at)
    is SessionEntry.Activation -> copy(writtenAt = at)
    is SessionEntry.ToolReport -> copy(writtenAt = at)
    is SessionEntry.Settings -> copy(writtenAt = at)
    is SessionEntry.Details -> copy(writtenAt = at)
    is SessionEntry.Outcome -> copy(writtenAt = at)
    is SessionEntry.ToolResult -> copy(writtenAt = at)
}

private class UnknownEntryReader(kind: String) : DeserializationStrategy<SessionEntry> {
    override val descriptor = buildClassSerialDescriptor(kind)
    override fun deserialize(decoder: Decoder): SessionEntry = SessionEntry.Unknown((decoder as JsonDecoder).decodeJsonElement().jsonObject)
}

/** Writes an Unknown entry's original type as the discriminator, then its other fields as read. */
private class UnknownEntryWriter(kind: String) : SerializationStrategy<SessionEntry> {
    override val descriptor = buildClassSerialDescriptor(kind)
    override fun serialize(encoder: Encoder, value: SessionEntry) =
        (encoder as JsonEncoder).encodeJsonElement(JsonObject((value as SessionEntry.Unknown).raw - "type"))
}

/** Run and decision records: kept through truncation, never shown or sent to a model. */
val SessionEntry.isRecord: Boolean
    get() = this is SessionEntry.RunStarted || this is SessionEntry.RunEnded || this is SessionEntry.InteractionResolved

@Serializable
sealed interface RunEndOutcome {
    @Serializable @SerialName("completed") data object Completed : RunEndOutcome
    @Serializable @SerialName("cancelled") data object Cancelled : RunEndOutcome
    @Serializable @SerialName("failed") data class Failed(val message: String) : RunEndOutcome
}

@Serializable
data class RunUsage(val inputTokens: Long = 0, val outputTokens: Long = 0)

@Serializable
enum class InteractionAuthority { @SerialName("kinuvo") Kinuvo, @SerialName("harness") Harness }

@Serializable
enum class ToolKind { @SerialName("execute") Execute, @SerialName("edit") Edit, @SerialName("read") Read, @SerialName("fetch") Fetch, @SerialName("other") Other }

/** Reads [SessionEntry] types this build doesn't know as [SessionEntry.Unknown] and writes them back; every Json that reads or writes Session entries installs it. */
val SessionEntryModule = SerializersModule {
    polymorphicDefaultDeserializer(SessionEntry::class) { kind -> kind?.let(::UnknownEntryReader) }
    polymorphicDefaultSerializer(SessionEntry::class) { value -> (value as? SessionEntry.Unknown)?.let { UnknownEntryWriter(it.kind) } }
}

@Serializable data class MessageInput(val name: String, val text: String)

/** What an Approval's decision came to, the same for every harness. */
@Serializable
enum class DecisionKind {
    @SerialName("allow_once") AllowOnce,
    @SerialName("allow_session") AllowForSession,
    @SerialName("allow_always") AllowAlways,
    @SerialName("reject_once") RejectOnce,
    @SerialName("reject_always") RejectAlways;

    companion object {
        /** The kind an external harness's option names, or null for one it makes up. */
        fun of(option: String?) = when (option) {
            "allow_once" -> AllowOnce
            "allow_always" -> AllowAlways
            "reject_once" -> RejectOnce
            "reject_always" -> RejectAlways
            else -> null
        }
    }
}
