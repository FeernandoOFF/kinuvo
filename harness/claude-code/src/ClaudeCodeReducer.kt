package kinuvo.harness.claudecode

import kinuvo.harness.HARNESS_STALLED
import kinuvo.harness.HarnessEvent
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal sealed interface ClaudeCodeEffect {
    data class Emit(val event: HarnessEvent) : ClaudeCodeEffect
    data class Reference(val sessionId: String) : ClaudeCodeEffect
    data class Phase(val phase: ExecutionPhase) : ClaudeCodeEffect
    /** The CLI showed it consumed the submitted turn. */
    data class Accepted(val run: RunId) : ClaudeCodeEffect
    data object Interrupt : ClaudeCodeEffect
    data object Kill : ClaudeCodeEffect
}

private const val MAX_RESULT_CHARS = 100_000
private const val MAX_SUMMARY_CHARS = 500

/**
 * One generation's turns as the CLI reports them. Synchronous and free of I/O: every call returns the effects the session performs, in order.
 * A turn is TurnStarted, its output and commits, then exactly one TurnTerminal; a lost generation reports Lost once and nothing after it.
 */
internal class ClaudeCodeReducer(previousSessionId: String?, private val generation: String) {
    private enum class Kind { Text, Thinking, Tool, Ignored }

    private class Block(val kind: Kind, val entryId: String, val toolId: String? = null, val toolName: String? = null) {
        val text = StringBuilder()
        val json = StringBuilder()
        var done = false
        var committed: SessionEntry? = null
    }

    private class Message(val id: String, val prefix: String) {
        val blocks = linkedMapOf<Int, Block>()
        /** Blocks that full assistant frames have carried so far; a frame may hold one block or all of them. */
        var cursor = 0
    }

    /** [held] waits for the policy hook to say whether the Kinuvo endpoint owns the call; [suppressed] calls are published by the endpoint's own decorator, not from the CLI's transcript. */
    private class Tool(val name: String, val args: String) {
        var held = false
        var suppressed = false
        val visible get() = !held && !suppressed
    }

    var sessionId: String? = previousSessionId
        private set
    /** The run a Stop was recorded for. */
    var stopping: RunId? = null
        private set
    val busy: Boolean get() = run != null
    val isLost: Boolean get() = lost

    /** Whether the running turn waits on a tool, which may take as long as it needs. */
    val usingTool: Boolean get() = tools.keys.any { it !in results }

    /** Says why the turn is about to be stopped. */
    fun stalled(reason: String): List<ClaudeCodeEffect> {
        val active = run
        if (lost || active == null || stopping != null) return emptyList()
        return mutableListOf<ClaudeCodeEffect>().also { notice("harness-stalled:${active.value}", HARNESS_STALLED, reason, it) }
    }

    private var run: RunId? = null
    private var written = false
    private var accepted = false
    private var lost = false
    private var answered = false
    private var streaming: Message? = null
    private var lastResult: String? = null
    private var anonymous = 0
    private val messages = linkedMapOf<String, Message>()
    private val frames = mutableSetOf<String>()
    private val tools = mutableMapOf<String, Tool>()
    private val delegated = mutableSetOf<String>()
    private val results = mutableMapOf<String, SessionEntry.ToolResult>()
    private val notices = mutableSetOf<String>()

    /** Reserves [runId] before its input is written, so output that comes straight back is already bound. */
    fun reserve(runId: RunId): List<ClaudeCodeEffect> {
        check(!lost) { "The Claude Code connection was lost" }
        check(run == null) { "The harness is already running a turn" }
        run = runId
        return listOf(ClaudeCodeEffect.Emit(HarnessEvent.TurnStarted(runId)), ClaudeCodeEffect.Phase(ExecutionPhase.Running))
    }

    /** The hook verified call [toolId] as delegated to the active Kinuvo MCP server, so its CLI transcript is suppressed; it may arrive before or after the call's blocks. */
    fun delegated(toolId: String): List<ClaudeCodeEffect> {
        if (lost || run == null) return emptyList()
        delegated += toolId
        tools[toolId]?.let { if (it.held) { it.held = false; it.suppressed = true } }
        return emptyList()
    }

    /** The input reached the CLI; a Stop that came first interrupts now. */
    fun written(): List<ClaudeCodeEffect> {
        if (lost || run == null) return emptyList()
        written = true
        return if (stopping != null) listOf(ClaudeCodeEffect.Interrupt) else emptyList()
    }

    /** A reserved run whose input was never written ends as cancelled here, since the CLI has nothing to end. */
    fun abandoned(): List<ClaudeCodeEffect> {
        val abandoned = run
        if (lost || abandoned == null || written) return emptyList()
        reset()
        return terminal(abandoned, RunEndOutcome.Cancelled, null)
    }

    fun stop(): List<ClaudeCodeEffect> {
        if (lost || run == null || stopping != null) return emptyList()
        stopping = run
        return if (written) listOf(ClaudeCodeEffect.Interrupt) else emptyList()
    }

    /** The CLI never ended the run [stopped] was recorded for. */
    fun stopExpired(stopped: RunId): List<ClaudeCodeEffect> =
        if (!lost && stopping == stopped && run == stopped) lost("Claude Code did not end the stopped turn in time") else emptyList()

    fun lost(reason: String): List<ClaudeCodeEffect> {
        if (lost) return emptyList()
        lost = true
        run = null
        stopping = null
        return listOf(ClaudeCodeEffect.Emit(HarnessEvent.Lost(reason)), ClaudeCodeEffect.Kill)
    }

    /** Revokes the generation without reporting anything. */
    fun close() {
        lost = true
        run = null
        stopping = null
    }

    fun receive(message: OutputMessage): List<ClaudeCodeEffect> {
        if (lost) return emptyList()
        val out = mutableListOf<ClaudeCodeEffect>()
        try {
            handle(message, out)
        } catch (e: ClaudeCodeProtocolException) {
            out += lost(e.message ?: "Protocol failure")
        }
        return out
    }

    private fun handle(message: OutputMessage, out: MutableList<ClaudeCodeEffect>) {
        when (message) {
            is OutputMessage.SystemInit -> {
                adopt(message.sessionId, out)
                if (message.permissionMode != null && message.permissionMode != "default") throw ClaudeCodeProtocolException("Claude Code runs in ${message.permissionMode} mode")
            }
            is OutputMessage.Other -> other(message, out)
            is OutputMessage.StreamEvent -> substantive(message.sessionId, message.parentToolUseId, out) { stream(decodeStreamEvent(message.event), out) }
            is OutputMessage.Assistant -> substantive(message.sessionId, message.parentToolUseId, out) { assistant(message, out) }
            is OutputMessage.User -> substantive(message.sessionId, message.parentToolUseId, out) { user(message, out) }
            is OutputMessage.Result -> if (message.uuid == null || message.uuid != lastResult) substantive(message.sessionId, null, out) { result(message, out) }
        }
    }

    private inline fun substantive(id: String?, parent: String?, out: MutableList<ClaudeCodeEffect>, block: () -> Unit) {
        adopt(id, out)
        if (parent != null) throw ClaudeCodeProtocolException("Sub-agent output is not supported")
        if (run == null) throw ClaudeCodeProtocolException("Output outside a turn")
        if (!accepted) {
            accepted = true
            out += ClaudeCodeEffect.Accepted(checkNotNull(run))
        }
        block()
    }

    private fun adopt(id: String?, out: MutableList<ClaudeCodeEffect>) {
        if (id.isNullOrBlank()) return
        val known = sessionId
        when {
            known == null -> { sessionId = id; out += ClaudeCodeEffect.Reference(id) }
            known != id -> throw ClaudeCodeProtocolException("Claude Code reported session $id, expected $known")
        }
    }

    private fun other(message: OutputMessage.Other, out: MutableList<ClaudeCodeEffect>) {
        if (message.type != "system" || message.subtype != "compact_boundary") return
        notice("compacted:$generation:${(message.raw["uuid"] as? JsonPrimitive)?.contentOrNull ?: ++anonymous}", "harness_compacted", "The harness compacted its context.", out)
    }

    private fun notice(id: String, code: String, text: String, out: MutableList<ClaudeCodeEffect>) {
        if (notices.add(id)) out += ClaudeCodeEffect.Emit(HarnessEvent.Commit(run, listOf(SessionEntry.Notice(id, code, text)), written = false))
    }

    private fun message(id: String) = messages.getOrPut(id) { Message(id, sessionId ?: generation) }

    private fun entryId(message: Message, index: Int) = "${message.prefix}:${message.id}:$index"

    private fun stream(input: StreamInput, out: MutableList<ClaudeCodeEffect>) {
        when (input) {
            is StreamInput.MessageStart -> streaming = message(input.messageId ?: "stream-${++anonymous}")
            is StreamInput.BlockStart -> {
                val message = streaming ?: message("stream-${++anonymous}").also { streaming = it }
                val id = entryId(message, input.index)
                val block = when (input.type) {
                    "text" -> Block(Kind.Text, id)
                    "thinking" -> Block(Kind.Thinking, id)
                    "tool_use" -> Block(Kind.Tool, id, input.toolId ?: throw ClaudeCodeProtocolException("Tool call without an id"), input.toolName ?: throw ClaudeCodeProtocolException("Tool call without a name"))
                    else -> Block(Kind.Ignored, id).also { unsupported(id, input.type, out) }
                }
                if (message.blocks.put(input.index, block) != null) throw ClaudeCodeProtocolException("Block ${input.index} started twice")
                if (input.text.isNotEmpty()) append(block, input.text, out)
            }
            is StreamInput.Delta -> {
                val block = streaming?.blocks?.get(input.index) ?: throw ClaudeCodeProtocolException("Delta for an unknown block")
                when {
                    input.kind == DeltaKind.Json -> if (block.kind == Kind.Tool) block.json.append(input.value)
                    block.kind == Kind.Text && input.kind == DeltaKind.Text || block.kind == Kind.Thinking && input.kind == DeltaKind.Thinking -> append(block, input.value, out)
                }
            }
            is StreamInput.BlockStop -> {
                val block = streaming?.blocks?.get(input.index) ?: throw ClaudeCodeProtocolException("Stop for an unknown block")
                block.done = true
                when (block.kind) {
                    Kind.Text -> if (block.text.isNotEmpty()) out += output(AgentEvent.TextMessageEnd(block.entryId, block.text.toString()))
                    Kind.Tool -> startTool(block.toolId!!, block.toolName!!, parseArguments(block.json.toString()), out)
                    else -> Unit
                }
            }
            StreamInput.Ignored -> Unit
        }
    }

    private fun append(block: Block, delta: String, out: MutableList<ClaudeCodeEffect>) {
        if (delta.isEmpty()) return
        block.text.append(delta)
        if (block.kind == Kind.Text) answered = true
        out += output(if (block.kind == Kind.Text) AgentEvent.TextMessageContent(block.entryId, delta) else AgentEvent.ThinkingContent(block.entryId, delta))
    }

    private fun output(event: AgentEvent) = ClaudeCodeEffect.Emit(HarnessEvent.Output(checkNotNull(run), event))

    private fun commit(entries: List<SessionEntry>, out: MutableList<ClaudeCodeEffect>) {
        if (entries.isNotEmpty()) out += ClaudeCodeEffect.Emit(HarnessEvent.Commit(run, entries, written = false))
    }

    private fun unsupported(id: String, type: String?, out: MutableList<ClaudeCodeEffect>) {
        if (type != "redacted_thinking") notice("$id:unsupported", "unsupported_content", "The harness returned unsupported content (${type ?: "unknown"}).", out)
    }

    private fun parseArguments(json: String): String = try {
        (ClaudeCodeJson.parseToJsonElement(json.ifBlank { "{}" }) as? JsonObject ?: throw ClaudeCodeProtocolException("Tool arguments are not an object")).toString()
    } catch (e: SerializationException) {
        throw ClaudeCodeProtocolException("Tool arguments are not valid JSON", e)
    }

    /** The CLI fills in defaults, such as Edit's `replace_all`, in only one of a call's two frames. */
    private fun sameArguments(one: String, other: String): Boolean {
        val a = ClaudeCodeJson.parseToJsonElement(one) as JsonObject
        val b = ClaudeCodeJson.parseToJsonElement(other) as JsonObject
        return (a.keys intersect b.keys).all { a[it] == b[it] } && (a.keys.containsAll(b.keys) || b.keys.containsAll(a.keys))
    }

    private fun startTool(id: String, name: String, args: String, out: MutableList<ClaudeCodeEffect>) {
        val known = tools[id]
        if (known == null) {
            val tool = Tool(name, args).also { tools[id] = it }
            when {
                id in delegated -> tool.suppressed = true
                name.startsWith(KINUVO_PREFIX) -> tool.held = true
                else -> out += output(AgentEvent.ToolCallStart(ToolCallId(id), name, args, knownIdentity(name)))
            }
        } else if (known.name != name || !sameArguments(known.args, args)) throw ClaudeCodeProtocolException("Tool call $id changed")
    }

    private fun assistant(frame: OutputMessage.Assistant, out: MutableList<ClaudeCodeEffect>) {
        frame.uuid?.let { if (!frames.add(it)) return }
        val api = frame.message
        val message = message(api.id ?: frame.uuid ?: throw ClaudeCodeProtocolException("Assistant message without an id"))
        val blocks = api.blocks
        val touched = blocks.mapIndexedNotNull { offset, block -> reconcile(message, message.cursor + offset, block, out) }
        message.cursor += blocks.size
        commitBlocks(touched, out)
    }

    private fun reconcile(message: Message, index: Int, content: ContentBlock, out: MutableList<ClaudeCodeEffect>): Block? = when (content) {
        is ContentBlock.Text -> reconcileText(message, index, Kind.Text, content.text, out)
        is ContentBlock.Thinking -> reconcileText(message, index, Kind.Thinking, content.thinking, out)
        is ContentBlock.ToolUse -> {
            val block = message.blocks.getOrPut(index) { Block(Kind.Tool, entryId(message, index), content.id, content.name) }
            if (block.kind != Kind.Tool || block.toolId != content.id) throw ClaudeCodeProtocolException("Conflicting content at block $index")
            block.done = true
            startTool(content.id, content.name, content.input.toString(), out)
            block
        }
        is ContentBlock.ToolResult -> null
        is ContentBlock.Unknown -> {
            unsupported(entryId(message, index), (content.raw["type"] as? JsonPrimitive)?.contentOrNull, out)
            null
        }
    }

    private fun reconcileText(message: Message, index: Int, kind: Kind, full: String, out: MutableList<ClaudeCodeEffect>): Block {
        val block = message.blocks.getOrPut(index) { Block(kind, entryId(message, index)) }
        if (block.kind != kind) throw ClaudeCodeProtocolException("Conflicting content at block $index")
        val streamed = block.text.toString()
        // The CLI leaves thinking it streamed out of the final message; what it streamed is all there is to keep.
        if (streamed != full && (kind == Kind.Text || full.isNotEmpty())) {
            if (!block.done && full.startsWith(streamed)) append(block, full.substring(streamed.length), out)
            else {
                block.text.clear().append(full)
                if (kind == Kind.Text && full.isNotEmpty()) answered = true
                entry(block)?.let { out += output(AgentEvent.ExecutionEntryChanged(it)) }
            }
        }
        if (kind == Kind.Text && !block.done && full.isNotEmpty()) out += output(AgentEvent.TextMessageEnd(block.entryId, full))
        block.done = true
        return block
    }

    private fun entry(block: Block): SessionEntry? = when (block.kind) {
        Kind.Text -> block.text.takeIf { it.isNotEmpty() }?.let { SessionEntry.AssistantMessage(it.toString(), block.entryId) }
        Kind.Thinking -> block.text.takeIf { it.isNotEmpty() }?.let { SessionEntry.Reasoning(it.toString(), messageId = block.entryId) }
        Kind.Tool -> tools[block.toolId]?.takeIf { it.visible }?.let { SessionEntry.ToolCall(ToolCallId(block.toolId!!), it.name, it.args, knownIdentity(it.name)) }
        Kind.Ignored -> null
    }

    /** Commits each block's entry once; a repeat of what was committed is a no-op, a change to it a failure. */
    private fun commitBlocks(blocks: List<Block>, out: MutableList<ClaudeCodeEffect>) {
        commit(blocks.mapNotNull { block ->
            val entry = entry(block) ?: return@mapNotNull null
            val before = block.committed
            if (before != null && before != entry) throw ClaudeCodeProtocolException("Conflicting final content for ${block.entryId}")
            entry.takeIf { before == null }?.also { block.committed = it }
        }, out)
    }

    private fun user(frame: OutputMessage.User, out: MutableList<ClaudeCodeEffect>) {
        for (block in frame.message.blocks) {
            if (block !is ContentBlock.ToolResult) continue
            val tool = tools[block.toolUseId] ?: throw ClaudeCodeProtocolException("Tool result without a call (${block.toolUseId})")
            release(block.toolUseId, tool, out)
            commitBlocks(messages.values.flatMap { it.blocks.values }.filter { it.toolId == block.toolUseId }, out)
            val output = render(block.content)
            val entry = SessionEntry.ToolResult(ToolCallId(block.toolUseId), tool.name, output, block.isError, identity = knownIdentity(tool.name))
            val before = results.put(block.toolUseId, entry)
            if (before == entry) continue
            if (before != null) throw ClaudeCodeProtocolException("Conflicting result for ${block.toolUseId}")
            if (tool.suppressed) continue
            out += output(AgentEvent.ToolCallResult(ToolCallId(block.toolUseId), output, block.isError, knownIdentity(tool.name)))
            commit(listOf(entry), out)
        }
    }

    /** A candidate the hook never took ownership of is the CLI's own call, so it is shown. */
    private fun release(id: String, tool: Tool, out: MutableList<ClaudeCodeEffect>) {
        if (!tool.held) return
        tool.held = false
        out += output(AgentEvent.ToolCallStart(ToolCallId(id), tool.name, tool.args, knownIdentity(tool.name)))
    }

    private fun render(content: JsonElement?): String {
        val text = when (content) {
            null, JsonNull -> ""
            is JsonPrimitive -> content.content
            is JsonArray -> content.joinToString("\n") { item ->
                val block = item as? JsonObject
                when (val type = (block?.get("type") as? JsonPrimitive)?.contentOrNull) {
                    "text" -> (block["text"] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    null -> item.toString()
                    else -> "[unsupported $type content]"
                }
            }
            else -> content.toString()
        }
        return if (text.length > MAX_RESULT_CHARS) text.take(MAX_RESULT_CHARS) + "\n[truncated]" else text
    }

    private fun result(result: OutputMessage.Result, out: MutableList<ClaudeCodeEffect>) {
        val run = checkNotNull(run)
        tools.forEach { (id, tool) -> release(id, tool, out) }
        val stopped = stopping == run
        val success = result.subtype == "success" && !result.isError
        val remaining = messages.values.flatMap { it.blocks.entries.sortedBy { block -> block.key }.map { block -> block.value } }
            .filter { it.committed == null && (it.kind != Kind.Tool || it.done) }
        val entries = remaining.mapNotNull(::entry)
        if (stopped) commit(listOf(SessionEntry.Notice("${run.value}:interrupted", "interrupted", "Stopped before it finished.", entries)), out)
        else {
            val answer = result.result?.takeIf { success && !answered && it.isNotBlank() }
                ?.let { SessionEntry.AssistantMessage(it, "${sessionId ?: generation}:result:${result.uuid ?: run.value}") }
            commit(entries + listOfNotNull(answer), out)
        }
        val outcome = when {
            stopped -> RunEndOutcome.Cancelled
            success -> RunEndOutcome.Completed
            else -> RunEndOutcome.Failed(failure(result))
        }
        val usage = result.usage?.let { RunUsage(it.inputTokens + it.cacheCreationInputTokens + it.cacheReadInputTokens, it.outputTokens) }
        lastResult = result.uuid
        reset()
        out += terminal(run, outcome, usage)
    }

    private fun failure(result: OutputMessage.Result): String {
        val detail = result.errors.joinToString("; ").ifBlank { result.result.orEmpty() }
        return "Claude Code ended the turn (${result.subtype})${if (detail.isBlank()) "" else ": $detail"}".take(MAX_SUMMARY_CHARS)
    }

    private fun terminal(run: RunId, outcome: RunEndOutcome, usage: RunUsage?) = listOf(
        ClaudeCodeEffect.Emit(HarnessEvent.TurnTerminal(run, outcome, usage)),
        ClaudeCodeEffect.Phase(ExecutionPhase.Idle),
    )

    private fun reset() {
        run = null
        stopping = null
        written = false
        accepted = false
        answered = false
        streaming = null
        messages.clear()
        frames.clear()
        tools.clear()
        delegated.clear()
        results.clear()
    }
}
