package kinuvo.harness.codex

import kinuvo.harness.HARNESS_STALLED
import kinuvo.harness.HarnessEvent
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal sealed interface CodexEffect {
    data class Emit(val event: HarnessEvent) : CodexEffect
    data class Phase(val phase: ExecutionPhase) : CodexEffect
    data class Interrupt(val turnId: String) : CodexEffect
    data object Kill : CodexEffect
}

private const val MAX_OUTPUT_CHARS = 100_000
private const val MAX_SUMMARY_CHARS = 500
private const val MAX_WARNED_SERVERS = 10

/**
 * Item types that execute something Kinuvo has not enabled; seeing one is a compatibility violation. A `plan` item is Codex's own output, not a
 * callable tool, so it and every other type not listed here is ignored.
 */
private val UnsupportedTools = setOf("dynamicToolCall", "functionCallOutput", "collabAgentToolCall", "subAgentActivity", "imageView", "imageGeneration", "sleep")

/** Hosted web search has no per-call gate; its items are expected only in a turn that was started with it enabled. */
private const val WEB_SEARCH_ITEM = "webSearch"
private val ToolItems = setOf("commandExecution", "fileChange", "mcpToolCall", WEB_SEARCH_ITEM)

/**
 * One generation's turns as Codex reports them. Synchronous and free of I/O: every call returns the effects the session performs, in order.
 * A turn is TurnStarted, its output and commits, then exactly one TurnTerminal; a lost generation reports Lost once and nothing after it.
 */
internal class CodexReducer(private val generation: String) {
    private enum class Kind { Text, Thinking, Command, Patch, Mcp, Ignored }

    private class Item(val kind: Kind, val type: String, val entryId: String) {
        val text = StringBuilder()
        val output = StringBuilder()
        var summaries = -1
        var done = false
        var committed = false
        var result: SessionEntry.ToolResult? = null

        fun collect(delta: String) {
            if (output.length < MAX_OUTPUT_CHARS) output.append(delta)
        }
    }

    var threadId: String? = null
        private set
    /** The run a Stop was recorded for. */
    var stopping: RunId? = null
        private set
    val busy: Boolean get() = run != null
    /** A run is reserved but its turn was never requested, so a stop can still abandon it. */
    val preparing: Boolean get() = run != null && !requested
    val isLost: Boolean get() = lost

    /** Whether the running turn waits on a tool, which may take as long as it needs. */
    val usingTool: Boolean get() = items.values.any { !it.done && it.type in ToolItems }

    /** Says why the turn is about to be stopped. */
    fun stalled(reason: String): List<CodexEffect> {
        val active = run
        if (lost || active == null || stopping != null) return emptyList()
        return mutableListOf<CodexEffect>().also { notice("harness-stalled:${active.value}", HARNESS_STALLED, reason, it) }
    }

    private var run: RunId? = null
    private var turnId: String? = null
    private var requested = false
    private var webSearch = false
    private var mcpTools = emptySet<String>()
    private var workspaceMcp = emptyMap<String, Set<String>>()
    private var lost = false
    private var failure: String? = null
    private var usage: RunUsage? = null
    private val items = linkedMapOf<String, Item>()
    private val notices = mutableSetOf<String>()

    /** Reserves [runId] before its turn is requested. */
    fun reserve(runId: RunId): List<CodexEffect> {
        check(!lost) { "The Codex connection was lost" }
        check(run == null) { "The harness is already running a turn" }
        run = runId
        return listOf(CodexEffect.Emit(HarnessEvent.TurnStarted(runId)), CodexEffect.Phase(ExecutionPhase.Running))
    }

    /** Whether the reserved run's turn is started with hosted web search, which only then may report web search items. */
    fun webSearch(enabled: Boolean) {
        webSearch = enabled
    }

    /**
     * The tools of the Kinuvo MCP server this run's Codex was verified to run, and the [workspace] MCP servers with their listed tools. The Server authors
     * Kinuvo's calls, so Codex's own items for them are dropped; a workspace server's calls are recorded as native tool calls; any other MCP call is a
     * violation. The turn gets one warning Notice naming the workspace servers.
     */
    fun mcp(tools: Set<String>, workspace: Map<String, Set<String>> = emptyMap()): List<CodexEffect> {
        mcpTools = tools
        workspaceMcp = workspace
        val active = run
        if (lost || active == null || workspace.isEmpty()) return emptyList()
        val names = workspace.keys.sorted().take(MAX_WARNED_SERVERS).joinToString(", ") { shown(it, 40) } + if (workspace.size > MAX_WARNED_SERVERS) " and more" else ""
        val out = mutableListOf<CodexEffect>()
        notice("harness-workspace-mcp:${active.value}", "harness_workspace_mcp", "This folder adds its own MCP servers: $names. Your Risk tolerance decides whether they start and which of their tools run.", out)
        return out
    }

    fun thread(id: String) {
        threadId = id
    }

    /** The `turn/start` request is about to be written; from here an unanswered request may have started the turn. */
    fun requested() {
        if (!lost && run != null) requested = true
    }

    /** Codex acknowledged the turn; a Stop that came first interrupts now. */
    fun accepted(id: String): List<CodexEffect> {
        if (lost || run == null) return emptyList()
        turnId = id
        return if (stopping != null) listOf(CodexEffect.Interrupt(id)) else emptyList()
    }

    /** A reserved run whose turn was never requested, or that Codex refused, ends as cancelled here, since Codex has nothing to end. */
    fun abandoned(refused: Boolean = false): List<CodexEffect> {
        val abandoned = run
        if (lost || abandoned == null || (requested && !refused)) return emptyList()
        reset()
        return terminal(abandoned, RunEndOutcome.Cancelled, null)
    }

    fun stop(): List<CodexEffect> {
        if (lost || run == null || stopping != null) return emptyList()
        stopping = run
        return turnId?.let { listOf(CodexEffect.Interrupt(it)) } ?: emptyList()
    }

    /** Codex never ended the run [stopped] was recorded for; until its turn is requested the session cancels it instead, however long preparing takes. */
    fun stopExpired(stopped: RunId): List<CodexEffect> =
        if (!lost && requested && stopping == stopped && run == stopped) lost("Codex did not end the stopped turn in time") else emptyList()

    /** A refused tool call of [runId], ordered with the rest of the turn's output; dropped once the turn has ended. */
    fun denied(runId: RunId, callId: String, reason: String): List<CodexEffect> {
        val active = run
        if (lost || active == null || active != runId) return emptyList()
        val out = mutableListOf<CodexEffect>()
        notice("harness-call-denied:${active.value}:$callId", "harness_call_denied", "Refused a tool call: $reason", out)
        return out
    }

    fun lost(reason: String): List<CodexEffect> {
        if (lost) return emptyList()
        lost = true
        run = null
        stopping = null
        return listOf(CodexEffect.Emit(HarnessEvent.Lost(reason)), CodexEffect.Kill)
    }

    /** Revokes the generation without reporting anything. */
    fun close() {
        lost = true
        run = null
        stopping = null
    }

    /** A notification of the active turn; anything else, or anything after the turn's end, is ignored. */
    fun receive(notification: CodexNotification): List<CodexEffect> {
        if (lost || run == null || turnId == null) return emptyList()
        val out = mutableListOf<CodexEffect>()
        try {
            handle(notification, out)
        } catch (e: CodexProtocolException) {
            out += lost(e.message ?: "Protocol failure")
        }
        return out
    }

    private fun verify(thread: String, turn: String) {
        if (thread != threadId || turn != turnId) throw CodexProtocolException("Codex reported output for another turn")
    }

    private fun handle(notification: CodexNotification, out: MutableList<CodexEffect>) {
        when (notification) {
            is CodexNotification.TurnStarted -> verify(notification.value.threadId, notification.value.turn.id)
            is CodexNotification.ItemStarted -> notification.value.let { verify(it.threadId, it.turnId); started(it.item, out) }
            is CodexNotification.ItemCompleted -> notification.value.let { verify(it.threadId, it.turnId); completed(it.item, out) }
            is CodexNotification.AgentMessageDelta -> delta(notification.value, Kind.Text) { append(it, notification.value.delta, out) }
            is CodexNotification.ReasoningDelta -> if (notification.summary) delta(notification.value, Kind.Thinking) { reasoning(it, notification.value, out) }
            is CodexNotification.CommandOutputDelta -> delta(notification.value, Kind.Command) { it.collect(notification.value.delta) }
            is CodexNotification.FileChangeDelta -> delta(notification.value, Kind.Patch) { it.collect(notification.value.delta) }
            is CodexNotification.TurnDiff -> verify(notification.value.threadId, notification.value.turnId)
            is CodexNotification.TokenUsageUpdated -> tokens(notification.value)
            is CodexNotification.Error -> notification.value.let {
                verify(it.threadId, it.turnId)
                if (!it.willRetry) failure = it.error.message
            }
            is CodexNotification.TurnCompleted -> completed(notification.value, out)
        }
    }

    private fun entryId(id: String) = "${threadId}:$id"

    private fun output(event: AgentEvent) = CodexEffect.Emit(HarnessEvent.Output(checkNotNull(run), event))

    private fun commit(entries: List<SessionEntry>, out: MutableList<CodexEffect>) {
        if (entries.isNotEmpty()) out += CodexEffect.Emit(HarnessEvent.Commit(run, entries, written = false))
    }

    private fun notice(id: String, code: String, text: String, out: MutableList<CodexEffect>) {
        if (notices.add(id)) commit(listOf(SessionEntry.Notice(id, code, text)), out)
    }

    private fun delta(value: DeltaNotification, kind: Kind, apply: (Item) -> Unit) {
        verify(value.threadId, value.turnId)
        val item = items[value.itemId] ?: throw CodexProtocolException("Delta for an unknown item")
        if (item.kind == Kind.Ignored || item.done) return
        if (item.kind != kind) throw CodexProtocolException("Delta for a ${item.type} item")
        apply(item)
    }

    private fun append(item: Item, delta: String, out: MutableList<CodexEffect>) {
        if (delta.isEmpty()) return
        item.text.append(delta)
        out += output(if (item.kind == Kind.Text) AgentEvent.TextMessageContent(item.entryId, delta) else AgentEvent.ThinkingContent(item.entryId, delta))
    }

    private fun reasoning(item: Item, value: DeltaNotification, out: MutableList<CodexEffect>) {
        val index = value.summaryIndex ?: 0
        val separator = if (index > item.summaries && item.text.isNotEmpty()) "\n\n" else ""
        item.summaries = maxOf(item.summaries, index)
        append(item, separator + value.delta, out)
    }

    /** A resumed thread reports the usage of its last turn before the new one starts; that is not this run's. */
    private fun tokens(value: TokenUsageNotification) {
        if (value.threadId != threadId || value.turnId != turnId) return
        val last = value.tokenUsage.last
        val before = usage ?: RunUsage()
        usage = RunUsage(before.inputTokens + last.inputTokens, before.outputTokens + last.outputTokens)
    }

    private fun started(item: CodexItem, out: MutableList<CodexEffect>) {
        items[item.id]?.let { if (it.type != item.type) throw CodexProtocolException("Item ${item.id} changed type") else return }
        if (item.type in UnsupportedTools || (item.type == WEB_SEARCH_ITEM && !webSearch)) throw CodexProtocolException("Codex ran a tool that is not enabled (${item.type.take(40)})")
        val workspace = item.type == "mcpToolCall" && item.server != null && item.server != KINUVO_MCP && item.tool in workspaceMcp[item.server].orEmpty()
        if (item.type == "mcpToolCall" && !workspace && (item.server != KINUVO_MCP || item.tool !in mcpTools)) throw CodexProtocolException("Codex ran a tool that is not enabled (mcpToolCall)")
        val id = entryId(item.id)
        val state = when (item.type) {
            "agentMessage" -> Item(Kind.Text, item.type, id).also { items[item.id] = it; item.text?.let { text -> append(it, text, out) } }
            "reasoning" -> Item(Kind.Thinking, item.type, id).also { items[item.id] = it }
            "commandExecution" -> Item(Kind.Command, item.type, id).also { items[item.id] = it; call(item, COMMAND_TOOL, commandArguments(item), out, nativeIdentity(COMMAND_TOOL)) }
            "fileChange" -> Item(Kind.Patch, item.type, id).also { items[item.id] = it; call(item, PATCH_TOOL, patchArguments(item), out, nativeIdentity(PATCH_TOOL)) }
            "mcpToolCall" -> if (workspace) Item(Kind.Mcp, item.type, id).also { items[item.id] = it; call(item, mcpName(item), item.arguments?.toString() ?: "{}", out) } else Item(Kind.Ignored, item.type, id).also { items[item.id] = it }
            else -> Item(Kind.Ignored, item.type, id).also { items[item.id] = it }
        }
        if (state.type == "contextCompaction") notice("compacted:$generation:${item.id}", "harness_compacted", "The harness compacted its context.", out)
    }

    private fun call(item: CodexItem, name: String, args: String, out: MutableList<CodexEffect>, identity: ToolIdentity? = null) {
        out += output(AgentEvent.ToolCallStart(ToolCallId(item.id), name, args, identity))
        commit(listOf(SessionEntry.ToolCall(ToolCallId(item.id), name, args, identity, files = item.changes.map { it.path })), out)
    }

    private fun commandArguments(item: CodexItem) = buildJsonObject {
        put("command", item.command.orEmpty())
        item.cwd?.let { put("cwd", it) }
    }.toString()

    private fun patchArguments(item: CodexItem) = buildJsonObject {
        put("changes", buildJsonArray { item.changes.forEach { add(buildJsonObject { put("path", it.path); put("kind", changeKind(it)) }) } })
    }.toString()

    private fun changeKind(change: CodexFileChange) = (change.kind?.get("type") as? JsonPrimitive)?.content ?: "update"

    private fun completed(item: CodexItem, out: MutableList<CodexEffect>) {
        started(item, out)
        val state = checkNotNull(items[item.id])
        when (state.kind) {
            Kind.Text -> text(state, item.text, out)
            Kind.Thinking -> thinking(state, item.summary.filter { it.isNotEmpty() }.joinToString("\n\n"), out)
            Kind.Command -> result(item, state, COMMAND_TOOL, item.aggregatedOutput ?: state.output.toString(), failed(item) || (item.exitCode ?: 0) != 0, out)
            Kind.Patch -> result(item, state, PATCH_TOOL, patchSummary(item, state), failed(item), out)
            Kind.Mcp -> result(item, state, mcpName(item), mcpOutput(item), failed(item) || item.error.isPresent(), out)
            Kind.Ignored -> Unit
        }
        state.done = true
    }

    private fun mcpName(item: CodexItem) = mcpToolName(item.server.orEmpty(), item.tool.orEmpty())

    private fun JsonElement?.isPresent() = this != null && this != JsonNull

    private fun mcpOutput(item: CodexItem): String {
        val error = ((item.error as? JsonObject)?.get("message") as? JsonPrimitive)?.contentOrNull
        if (error != null) return error
        val content = (item.result as? JsonObject)?.get("content") as? JsonArray
        return content.orEmpty().mapNotNull { ((it as? JsonObject)?.get("text") as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
    }

    private fun failed(item: CodexItem) = item.status == "failed" || item.status == "declined"

    private fun text(state: Item, final: String?, out: MutableList<CodexEffect>) {
        val full = final ?: state.text.toString()
        val streamed = state.text.toString()
        if (state.done) {
            if (full != streamed) throw CodexProtocolException("Conflicting final content for ${state.entryId}")
            return
        }
        if (full != streamed) {
            if (full.startsWith(streamed)) append(state, full.substring(streamed.length), out)
            else {
                state.text.clear().append(full)
                if (full.isNotEmpty()) out += output(AgentEvent.ExecutionEntryChanged(SessionEntry.AssistantMessage(full, state.entryId)))
            }
        }
        if (full.isNotEmpty()) {
            out += output(AgentEvent.TextMessageEnd(state.entryId, full))
            state.committed = true
            commit(listOf(SessionEntry.AssistantMessage(full, state.entryId)), out)
        }
    }

    private fun thinking(state: Item, full: String, out: MutableList<CodexEffect>) {
        if (state.done) return
        val streamed = state.text.toString()
        if (full.isNotEmpty() && full != streamed) {
            if (full.startsWith(streamed)) append(state, full.substring(streamed.length), out) else state.text.clear().append(full)
        }
        val text = state.text.toString()
        if (text.isNotEmpty()) {
            state.committed = true
            commit(listOf(SessionEntry.Reasoning(text, messageId = state.entryId)), out)
        }
    }

    private fun patchSummary(item: CodexItem, state: Item): String {
        val summary = item.changes.joinToString("\n") { "${changeKind(it)} ${it.path}" }
        val diffs = item.changes.filter { it.diff.isNotBlank() }.joinToString("\n") { "--- ${it.path}\n${it.diff}" }
        return listOf(summary, diffs, state.output.toString()).filter { it.isNotBlank() }.joinToString("\n")
    }

    private fun result(item: CodexItem, state: Item, name: String, raw: String, isError: Boolean, out: MutableList<CodexEffect>) {
        val bounded = if (raw.length > MAX_OUTPUT_CHARS) raw.take(MAX_OUTPUT_CHARS) + "\n[truncated]" else raw
        val text = if (bounded.isBlank() && item.status == "declined") "Kinuvo did not approve this call, so it did not run." else bounded
        val entry = SessionEntry.ToolResult(ToolCallId(item.id), name, text, isError, exitCode = item.exitCode)
        val before = state.result
        if (before == entry) return
        if (before != null) throw CodexProtocolException("Conflicting result for ${item.id}")
        state.result = entry
        out += output(AgentEvent.ToolCallResult(ToolCallId(item.id), text, isError))
        commit(listOf(entry), out)
    }

    private fun completed(value: TurnNotification, out: MutableList<CodexEffect>) {
        verify(value.threadId, value.turn.id)
        val run = checkNotNull(run)
        val stopped = stopping == run
        val remaining = items.values.filter { !it.committed && it.text.isNotEmpty() && (it.kind == Kind.Text || it.kind == Kind.Thinking) }.map {
            if (it.kind == Kind.Text) SessionEntry.AssistantMessage(it.text.toString(), it.entryId) else SessionEntry.Reasoning(it.text.toString(), messageId = it.entryId)
        }
        if (stopped) commit(listOf(SessionEntry.Notice("${run.value}:interrupted", "interrupted", "Stopped before it finished.", remaining)), out) else commit(remaining, out)
        val outcome = when {
            stopped -> RunEndOutcome.Cancelled
            value.turn.status == "completed" -> RunEndOutcome.Completed
            value.turn.status == "failed" -> RunEndOutcome.Failed(failure(value.turn))
            value.turn.status == "interrupted" -> RunEndOutcome.Failed("Codex interrupted the turn")
            else -> throw CodexProtocolException("Codex ended the turn as ${value.turn.status.take(40)}")
        }
        val reported = usage
        reset()
        out += terminal(run, outcome, reported)
    }

    private fun failure(turn: CodexTurn): String {
        val detail = redactSecrets(turn.error?.message ?: failure.orEmpty())
        return "Codex failed the turn${if (detail.isBlank()) "" else ": $detail"}".take(MAX_SUMMARY_CHARS)
    }

    private fun terminal(run: RunId, outcome: RunEndOutcome, usage: RunUsage?) = listOf(
        CodexEffect.Emit(HarnessEvent.TurnTerminal(run, outcome, usage)),
        CodexEffect.Phase(ExecutionPhase.Idle),
    )

    private fun reset() {
        run = null
        turnId = null
        stopping = null
        requested = false
        webSearch = false
        mcpTools = emptySet()
        workspaceMcp = emptyMap()
        failure = null
        usage = null
        items.clear()
    }
}
