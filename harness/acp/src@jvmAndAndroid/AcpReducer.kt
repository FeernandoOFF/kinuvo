package kinuvo.harness.acp

import java.util.Base64
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.ExecutionSink
import kinuvo.harness.ExecutionState
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import kotlin.uuid.Uuid

/** All source updates, completion and loss pass through this queue. */
internal class AcpReducer(private val state: ExecutionState,
    val lane: AcpLane? = null,
    private val turnEnded: () -> Unit = {},
    private val persist: suspend (AttachmentData) -> Attachment = { error("Output attachment persistence is unavailable") },
) {
    private val queue = Mutex()
    private val sink: ExecutionSink = state.boundSink().let { real -> lane?.let { LanedSink(real, it, { RunId(runId()) }, { active }, state::committed) } ?: real }
    private var turn = 0L
    private var active = false
    private var harnessRunning = false
    private var lost = false
    private val entries = linkedMapOf<SessionEntryIdentity, SessionEntry>()
    private val attachments = mutableMapOf<Pair<String, String>, Attachment>()
    private val serverTools = mutableSetOf<String>()
    private val tools = mutableMapOf<String, JsonObject>()
    /** The tool call each display terminal belongs to, by terminal id. */
    private val terminals = mutableMapOf<String, String>()
    private val finalized = mutableMapOf<Pair<String, String>, JsonObject>()
    private val currentSources = mutableMapOf<Pair<String, String>, JsonObject>()
    private fun id(source: String) = "${state.generation}:$turn:$source"
    private fun runId() = "${state.generation}:$turn"

    private suspend fun start(requested: RunId? = null, dispatched: Boolean = false) {
        if (active) return
        turn++
        serverTools.clear()
        active = true
        harnessRunning = false
        lane?.started(requested, RunId(runId()), dispatched)
        sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running))
        sink.publish(AgentEvent.RunStarted(RunId(runId())))
    }

    /** Starts the dispatched turn and returns its token, which [rejected] needs to settle only this dispatch. */
    suspend fun submitted(requested: RunId? = null): Long = queue.withLock {
        check(!lost)
        if (lane != null && active) throw ExecutionRejected("The harness is already running a turn")
        start(requested, dispatched = true)
        turn
    }

    suspend fun rejected(dispatch: Long? = null): Boolean = queue.withLock {
        if (lane != null) return@withLock refusedOnLane(lane, dispatch)
        if (lost || !active || entries.isNotEmpty() || currentSources.isNotEmpty()
            || serverTools.isNotEmpty() || state.hasStartedTool() || state.snapshot().pending.isNotEmpty())
            return@withLock false
        active = false
        true
    }

    /** A dispatch stopped before its prompt was written: the harness has no turn to end, so it ends here. */
    suspend fun abandoned(requested: RunId) = queue.withLock {
        val ours = active && !harnessRunning
        if (ours) active = false
        lane?.abandoned(requested, ours)
        if (ours && !lost && state.snapshot().phase != ExecutionPhase.Lost) state.update(ExecutionPhase.Idle, "cancelled")
    }

    /** A ported prompt's refusal is settled from what the lane has sent: ended if its start escaped, else adopted if the harness started it, else dropped. */
    private suspend fun refusedOnLane(lane: AcpLane, dispatch: Long?): Boolean {
        if (lost) return false
        // Its turn already ended, or a newer one started since: that turn keeps its own end; only the refusal is reported.
        if (dispatch != null && (!active || turn != dispatch)) return true
        if (!active) return false
        when {
            lane.escaped() -> lane.refused()
            harnessRunning -> lane.adopt()
            else -> { active = false; lane.discard() }
        }
        return true
    }

    /** Commits [entries] the harness raised outside its output, e.g. a refused call's Notice: the turn's when one is active, otherwise the Session's. */
    suspend fun notice(entries: List<SessionEntry>) = queue.withLock { sink.commit(entries) }

    /** The tool call [toolCallId] as the harness has reported it so far. */
    suspend fun reported(toolCallId: String): JsonObject? = queue.withLock { tools[toolCallId] }

    suspend fun update(raw: JsonObject) = queue.withLock {
        if (lost) return@withLock
        val kind = raw.string("sessionUpdate") ?: return@withLock
        if (kind == "state_update") {
            val phase = raw["state"] as? JsonObject ?: raw
            when (phase.string("state") ?: phase.string("type")) {
                "running" -> { if (active) harnessRunning = true; start() }
                "requires_action" -> { if (active) harnessRunning = true; start(); sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.RequiresAction)) }
                "idle" -> if (active) finish(phase.string("stopReason"))
            }
            return@withLock
        }
        if (kind == "terminal_update") {
            val code = ((raw["exitStatus"] as? JsonObject)?.get("exitCode") as? JsonPrimitive)?.intOrNull ?: return@withLock
            val source = terminals[raw.string("terminalId")] ?: return@withLock
            tools[source] = JsonObject(tools[source].orEmpty() + ("exitCode" to JsonPrimitive(code)))
            val local = SessionEntryIdentity("tool_result", id(source))
            (entries[local] as? SessionEntry.ToolResult)?.let { if (active) put(it.copy(exitCode = code)) }
            return@withLock
        }
        if (kind == "compaction_update") {
            val update = raw["update"] as? JsonObject ?: raw
            if (update.string("status") == "completed") {
                val notice = SessionEntry.Notice("compacted:${state.generation}:${update.string("compactionId") ?: Uuid.random()}", "harness_compacted", "The harness compacted its context.")
                if (active) put(notice) else sink.commit(listOf(notice))
            }
            return@withLock
        }
        if (kind.startsWith("user_message")) return@withLock // Runtime owns local submission and acceptance binding.
        if (kind == "plan" || kind == "plan_update") {
            if (!active) return@withLock
            val plan = if (kind == "plan_update") raw["plan"] as? JsonObject ?: return@withLock else raw
            val output = (plan["entries"] as? JsonArray)?.let(::checklist)
                ?: plan.string("content")?.takeIf { plan.string("type") == "markdown" }
                ?: return@withLock
            val source = plan.string("planId") ?: "default"
            put(SessionEntry.ToolResult(ToolCallId("plan:${runId()}:$source"), "Plan", output))
            return@withLock
        }
        val role = when {
            kind.startsWith("agent_message") -> "assistant"
            kind.startsWith("agent_thought") -> "reasoning"
            kind.startsWith("tool_call") -> "tool"
            else -> return@withLock
        }
        val source = raw.string(if (role == "tool") "toolCallId" else "messageId") ?: return@withLock
        val key = role to source
        if (role == "tool") {
            // Kinuvo records its own tool calls; a call first reported without its server stays as reported.
            if (source in serverTools || raw.isKinuvoTool() && source !in tools) { serverTools += source; return@withLock }
        }
        if (!active && finalized.containsKey(key)) {
            if (finalized[key] != raw) sink.commit(listOf(SessionEntry.Notice(Uuid.random().toString(),
                "unsupported_history_change", "The harness changed finalized output; saved history was preserved.")))
            return@withLock
        }
        start()
        currentSources[key] = raw
        val local = id(source)
        if (role == "tool") {
            val fields = tools[source].orEmpty() + raw.filterKeys { it != "sessionUpdate" }
            val merged = if (kind == "tool_call_content_chunk") {
                val previous = tools[source]?.get("content")
                val content = (previous as? JsonArray)?.toList() ?: listOfNotNull(previous)
                JsonObject(fields + ("content" to JsonArray(content + listOfNotNull(raw["content"]))))
            } else JsonObject(fields)
            tools[source] = merged
            (merged["content"] as? JsonArray ?: JsonArray(listOfNotNull(merged["content"]))).forEach { item ->
                (item as? JsonObject)?.takeIf { it.string("type") == "terminal" }?.string("terminalId")?.let { terminals[it] = source }
            }
            val toolKind = merged.toolKind()
            val files = (merged["locations"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.string("path") }
            put(SessionEntry.ToolCall(ToolCallId(local), merged.string("title") ?: "Tool", merged["rawInput"]?.toString().orEmpty(), kind = toolKind, files = files))
            val status = merged.string("status")
            if (status in setOf("completed", "failed", "cancelled") || "rawOutput" in merged || "content" in raw) {
                val media = media(merged["content"])
                put(SessionEntry.ToolResult(ToolCallId(local), merged.string("title") ?: "Tool",
                    merged["rawOutput"]?.let { (it as? JsonPrimitive)?.content ?: it.toString() } ?: text(merged["content"]),
                    status in setOf("failed", "cancelled"), media, kind = toolKind, exitCode = merged.exitCode(), files = files))
            }
        } else {
            val identity = SessionEntryIdentity(role, local)
            val previous = entries[identity]
            val fragment = text(raw["content"])
            val old = when (previous) { is SessionEntry.AssistantMessage -> previous.text; is SessionEntry.Reasoning -> previous.text; else -> "" }
            val value = (if (kind.endsWith("_chunk")) old else "") + fragment
            val entry = if (role == "assistant") SessionEntry.AssistantMessage(value, local) else SessionEntry.Reasoning(value, messageId = local)
            entries[identity] = entry
            if (kind.endsWith("_chunk") && fragment.isNotEmpty()) sink.publish(if (role == "assistant")
                AgentEvent.TextMessageContent(local, fragment) else AgentEvent.ThinkingContent(local, fragment))
            else sink.publish(AgentEvent.ExecutionEntryChanged(entry))
            val attachments = media(raw["content"])
            if (attachments.isNotEmpty()) {
                val mediaId = "$local:media"
                val previousMedia = entries[SessionEntryIdentity("tool_result", mediaId)] as? SessionEntry.ToolResult
                val combined = if (kind.endsWith("_chunk")) (previousMedia?.attachments.orEmpty() + attachments).distinctBy { it.id } else attachments
                put(SessionEntry.ToolResult(ToolCallId(mediaId), "Attachment", "", attachments = combined))
            }
        }
    }

    private fun JsonObject.isKinuvoTool(): Boolean {
        val input = this["rawInput"] as? JsonObject
        val title = string("title").orEmpty()
        return input?.string("server") == "kinuvo" || input?.string("serverName") == "kinuvo" ||
            title.startsWith("mcp.kinuvo.") || title.startsWith("mcp__kinuvo__")
    }

    private fun checklist(entries: JsonArray) = entries.filterIsInstance<JsonObject>().mapNotNull { entry ->
        val content = entry.string("content")?.lineSequence()?.joinToString(" ") ?: return@mapNotNull null
        when (entry.string("status")) {
            "completed" -> "- [x] $content"
            "in_progress" -> "- [ ] $content (in progress)"
            else -> "- [ ] $content"
        }
    }.joinToString("\n")

    private suspend fun put(entry: SessionEntry) {
        entries[requireNotNull(entry.identity())] = entry
        sink.publish(AgentEvent.ExecutionEntryChanged(entry))
    }

    /** A ported turn's completion is published uninterruptibly together with what the lane is told, so a stop can't split them. */
    private suspend fun finish(reason: String?) {
        if (lane == null) return complete(reason)
        withContext(NonCancellable) {
            complete(reason) {
                lane.ended(when {
                    reason == "cancelled" -> RunEndOutcome.Cancelled
                    reason != null && reason !in setOf("end_turn", "max_tokens", "max_turn_requests") -> RunEndOutcome.Failed("The harness stopped this turn ($reason).")
                    else -> RunEndOutcome.Completed
                }, RunId(runId()))
                // Also done at the end of complete(); done here so a failed Idle publish can't end the turn twice.
                finalized.putAll(currentSources)
                currentSources.clear(); entries.clear(); tools.clear(); attachments.clear(); active = false
            }
        }
    }

    private suspend fun complete(reason: String?, terminated: suspend () -> Unit = {}) {
        val interrupted = reason != null && reason !in setOf("end_turn", "max_tokens", "max_turn_requests")
        val batch = entries.values.toList()
        sink.commit(if (interrupted) listOf(SessionEntry.Notice("${runId()}:interrupted", "interrupted",
            "The harness stopped this turn ($reason).", batch)) else batch)
        sink.publish(when {
            reason == "cancelled" -> AgentEvent.RunFinished(RunId(runId()), cancelled = true)
            interrupted -> AgentEvent.RunError(RunId(runId()), "The harness stopped this turn ($reason).")
            else -> AgentEvent.RunFinished(RunId(runId()))
        })
        terminated()
        turnEnded()
        sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
        state.update(ExecutionPhase.Idle, reason)
        finalized.putAll(currentSources)
        currentSources.clear(); entries.clear(); tools.clear(); attachments.clear(); active = false
    }

    suspend fun lost(brokerLost: suspend () -> Unit) = queue.withLock {
        if (lost) return@withLock
        lost = true
        // Runtime's sink wrapper checkpoints these live drafts. Loss is never successful completion.
        if (lane == null) brokerLost()
        else try { brokerLost() } finally { withContext(NonCancellable) { lane.lost() } }
    }

    private suspend fun media(content: JsonElement?): List<Attachment> {
        val blocks = when (content) { is JsonArray -> content; null -> emptyList(); else -> listOf(content) }
        return blocks.flatMap { element ->
            val block = element as? JsonObject ?: return@flatMap emptyList()
            val nested = block["content"] ?: block["resource"]
            if (nested != null) return@flatMap media(nested)
            if (block.string("type") == "image" || "blob" in block) {
                try {
                    val data = block.string("data") ?: block.string("blob") ?: throw IllegalArgumentException("Image bytes unavailable")
                    val mime = block.string("mimeType") ?: "application/octet-stream"
                    val extension = when (mime) {
                        "image/png" -> "png"
                        "image/jpeg" -> "jpg"
                        "image/gif" -> "gif"
                        "image/webp" -> "webp"
                        "text/plain" -> "txt"
                        "text/csv" -> "csv"
                        "application/json" -> "json"
                        else -> throw IllegalArgumentException("Unsupported output MIME: $mime")
                    }
                    require(data.length <= (MAX_ATTACHMENT_BYTES + 2) / 3 * 4) { "Output media is too large" }
                    val bytes = Base64.getDecoder().decode(data)
                    require(bytes.isNotEmpty() && bytes.size <= MAX_ATTACHMENT_BYTES) { "Invalid output media size" }
                    val signature = when (mime) {
                        "image/png" -> bytes.take(8) == listOf(137, 80, 78, 71, 13, 10, 26, 10).map { it.toByte() }
                        "image/jpeg" -> bytes.take(3) == listOf(255, 216, 255).map { it.toByte() }
                        "image/gif" -> bytes.take(6).toByteArray().decodeToString() in setOf("GIF87a", "GIF89a")
                        "image/webp" -> bytes.size >= 12 && bytes.copyOfRange(0, 4).decodeToString() == "RIFF" && bytes.copyOfRange(8, 12).decodeToString() == "WEBP"
                        else -> true
                    }
                    require(signature) { "Output bytes do not match $mime" }
                    val attachment = Attachment(Uuid.random().toString(), "Harness-output.$extension", mime, bytes.size)
                    val key = mime to data
                    listOf(attachments[key] ?: run {
                        require(attachments.size < MAX_ATTACHMENTS && attachments.values.sumOf { it.size } + bytes.size <= MAX_ATTACHMENT_TOTAL_BYTES) { "Too much output media" }
                        persist(AttachmentData(attachment, data)).also {
                            require(it.mimeType == mime) { "Stored output MIME does not match $mime" }
                            attachments[key] = it
                        }
                    })
                } catch (e: IllegalArgumentException) {
                    put(SessionEntry.Notice("${runId()}:output_media", "invalid_output_media",
                        "The harness returned media that was dropped: ${e.message}"))
                    emptyList()
                }
            } else if (block.string("type") in setOf("audio", "resource_link")) {
                put(SessionEntry.Notice(Uuid.random().toString(), "unsupported_content", "The harness returned unsupported media."))
                emptyList()
            } else emptyList()
        }
    }
}

private fun JsonObject.toolKind(): ToolKind? = when (string("kind")) {
    null -> null
    "execute" -> ToolKind.Execute
    "edit", "delete", "move" -> ToolKind.Edit
    "read", "search" -> ToolKind.Read
    "fetch" -> ToolKind.Fetch
    else -> ToolKind.Other
}

private fun JsonObject.exitCode(): Int? = listOfNotNull(
    get("exitCode"),
    ((get("_meta") as? JsonObject)?.get("terminal_exit") as? JsonObject)?.get("exit_code"),
    (get("rawOutput") as? JsonObject)?.let { it["exitCode"] ?: it["exit_code"] },
).firstNotNullOfOrNull { (it as? JsonPrimitive)?.intOrNull }

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
private fun text(content: JsonElement?): String = when (content) {
    is JsonArray -> content.joinToString("") { text(it) }
    is JsonObject -> content.string("text") ?: when (content.string("type")) {
        "diff" -> listOfNotNull(content.string("path"), content.string("oldText"), content.string("newText")).joinToString("\n")
        "terminal" -> "Terminal: ${content.string("terminalId").orEmpty()}"
        else -> text(content["content"] ?: content["resource"])
    }
    else -> ""
}
