package kinuvo.harness.builtin

import kinuvo.harness.ModelClient
import kinuvo.harness.FinishReason
import kinuvo.harness.ModelError
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelRequest
import kinuvo.protocol.model.ModelTier
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.tool.ToolNames
import kotlinx.coroutines.CancellationException

/** A model request failed; [error] says why, and its message is what the run reports. */
class ModelFailure(val error: ModelError) : Exception(error.message)

/** One entry of a chat request: [sent] is what the model sees, e.g. a Result-limited tool result; [original] is what the log holds. */
internal class ChatItem(val sent: SessionEntry, val original: SessionEntry = sent)

internal data class ChatRequest(val instructions: String, val items: List<ChatItem>) {
    val history get() = items.map { it.sent }
}

/**
 * The built-in chat loop on a [ModelClient]: each step loads the request from the Session log (draining steering), compacts it
 * when it no longer fits, streams the response and runs its tool calls through the gate, until the model answers, the step limit
 * or the Tool-call budget ends the turn. Small-model guards: repeats, similar searches, a per-turn call budget, answer nudges.
 */
internal class ChatLoop(
    private val client: ModelClient,
    private val model: String,
    private val provider: String,
    private val session: RunSession,
    private val calls: ToolCalls,
    private val trace: RunTrace = RunTrace.None,
    private val parent: TraceSpan? = null,
) {
    private val profile = session.profile
    private val callsPerTurn = profile.tools.callsPerTurn
    private val answerNudge = callsPerTurn != null
    private val answerAfterSearch = profile.tier == ModelTier.Micro
    private var requests = 0
    private val searches = mutableMapOf<String, MutableList<Set<String>>>()
    private var forceAnswer = false
    private val failed = mutableSetOf<Pair<String, String>>()
    private var repeats = 0
    private var repeatedSuccess = false
    private var lastSuccessful: Pair<String, String>? = null

    suspend fun run() {
        while (true) {
            checkRepeats()
            var request = session.request()
            if (session.needsCompaction(request)) request = session.compact(request, ::summarize)
            val pending = respond(request)
            if (pending.isNotEmpty()) execute(pending)
            if (session.response.finish == FinishReason.Length)
                throw ModelFailure(ModelError.Incomplete("The model's response was truncated at its output length limit; the work is unfinished. Send another message to continue."))
            if (pending.isEmpty()) return
        }
    }

    private fun checkRepeats() = check(repeats < 2) {
        if (repeatedSuccess) "Stopped: the model kept repeating an action that already succeeded" else "Stopped: the model kept repeating a tool call that failed"
    }

    private suspend fun respond(request: ChatRequest): List<SessionEntry.ToolCall> {
        checkRepeats()
        val finalAnswer = requests++ >= profile.maxSteps || forceAnswer || answerNudge && repeats > 0 || callsPerTurn?.let { calls.executedCalls >= it } == true
        val hide = if (finalAnswer) emptySet() else hidden()
        var tools = if (finalAnswer) emptyList() else session.specs.filterNot { it.name in hide }
        val notes = mutableListOf<String>()
        if (finalAnswer) notes += ANSWER_NOW
        else if (answerNudge && calls.executedCalls > 0) notes += ANSWER_NUDGE
        var answering = finalAnswer
        try { stream(request, tools, notes) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (finalAnswer || !answerNudge || e !is ModelFailure || !e.error.retryable || session.response.visibleOutput || session.calls.isNotEmpty()) throw e
            tools = emptyList()
            notes += ANSWER_NOW
            answering = true
            try { stream(request, tools, notes) }
            catch (c: CancellationException) { throw c }
            catch (_: Exception) { throw e }
        }
        if (answering && session.calls.isNotEmpty()) throw RequestLimitReached()
        if (session.text().isNotEmpty()) session.emit(AgentEvent.TextMessageEnd(session.messageId, session.text()))
        return session.calls
    }

    private suspend fun stream(request: ChatRequest, tools: List<kinuvo.harness.ToolSpec>, notes: List<String>) {
        session.response.reset()
        session.requests.start()
        session.startRequest()
        val modelRequest = ModelRequest(model, request.instructions, request.history + notes.map { SessionEntry.Context(it) }, tools)
        trace.span("chat $model", parent, chatAttributes()) { span ->
            try {
                client.stream(modelRequest).collect { event ->
                    session.requests.event(event)
                    session.response.event(event)
                    when (event) {
                        is ModelEvent.TextDelta -> session.emit(AgentEvent.TextMessageContent(session.messageId, event.text))
                        is ModelEvent.ReasoningDelta -> session.emit(AgentEvent.ThinkingContent(session.messageId, event.text))
                        is ModelEvent.Finished -> span.finished(event)
                        else -> Unit
                    }
                }
            } finally {
                session.saveResponse()
            }
            session.response.failure?.let { throw it }
            if (session.response.finish == null) throw ModelFailure(ModelError.Incomplete("The model's stream ended without a finish"))
        }
    }

    /** One Compaction request, measured as Compaction; it streams nothing to clients. */
    private suspend fun summarize(instructions: String, history: List<SessionEntry>): String = trace.span("chat $model", parent, chatAttributes()) { span ->
        session.requests.start()
        val text = StringBuilder()
        var error: ModelError? = null
        var finished = false
        try {
            client.stream(ModelRequest(model, instructions, history)).collect { event ->
                session.requests.event(event)
                when (event) {
                    is ModelEvent.TextDelta -> text.append(event.text)
                    is ModelEvent.Finished -> { finished = true; span.finished(event) }
                    is ModelEvent.Failed -> error = event.error
                    else -> Unit
                }
            }
        } catch (e: Throwable) {
            session.requests.finish(false)
            throw e
        }
        session.requests.finish(error == null && finished)
        error?.let { throw ModelFailure(it) }
        if (!finished) throw ModelFailure(ModelError.Incomplete("The model's stream ended without a finish"))
        text.toString()
    }

    private suspend fun execute(pending: List<SessionEntry.ToolCall>) {
        var rest = pending
        while (rest.isNotEmpty()) {
            checkRepeats()
            val call = rest.first()
            val key = call.name to canonical(call.args)
            val name = session.toolName(call.name)
            val result = trace.span("execute_tool $name", parent, mapOf("gen_ai.operation.name" to "execute_tool", "gen_ai.tool.name" to name,
                "gen_ai.tool.type" to "function", "gen_ai.tool.call.id" to call.id.value), failure = { if (it.isError) "tool_error" else null }) {
                decide(call, key)
            }
            if (result.isError) failed += key else lastSuccessful = key
            record(result)
            rest = rest.drop(1)
            if (!profile.tools.parallelCalls) {
                rest.forEach { record(skipped(it, SKIPPED_CALL, true)) }
                rest = emptyList()
            }
        }
    }

    private suspend fun decide(call: SessionEntry.ToolCall, key: Pair<String, String>): SessionEntry.ToolResult {
        if (key == lastSuccessful && !calls.repeatable(call.name)) {
            repeats++
            repeatedSuccess = true
            return skipped(call, "This exact action already succeeded. Use its result and answer the user; don't repeat it.", true)
        }
        if (key in failed && !calls.search(call.name, call.args)) {
            repeats++
            return skipped(call, "This exact call already failed in this turn. Don't repeat it; try something else or answer the user.", true)
        }
        val query = if (calls.search(call.name, call.args)) searchWords(call.args) else emptySet()
        val previous = searches.getOrPut(call.name) { mutableListOf() }
        refusal(call)?.let { return skipped(call, it, true) }
        if (query.isNotEmpty() && previous.any { similarSearch(it, query) }) return skipped(call, SEARCHED, false).also { forceAnswer = true }
        if (callsPerTurn?.let { calls.executedCalls >= it } == true && !calls.internal(call.name)) return skipped(call, SKIPPED_CALL, true)
        if (query.isNotEmpty()) previous += query
        return calls.call(call).also { if (answerAfterSearch && query.isNotEmpty() && !it.isError) forceAnswer = true }
    }

    /** A call the loop answers itself, shown to clients as started and finished like any other. */
    private suspend fun skipped(call: SessionEntry.ToolCall, text: String, error: Boolean): SessionEntry.ToolResult {
        session.toolStarted(call.id)
        session.emit(AgentEvent.ToolCallStart(call.id, call.name, call.args, call.identity))
        return SessionEntry.ToolResult(call.id, call.name, text, isError = error, identity = call.identity)
    }

    private suspend fun record(result: SessionEntry.ToolResult) {
        session.append(result)
        session.emit(AgentEvent.ToolCallResult(result.id, result.output, result.isError, result.identity))
    }

    private suspend fun memoryUnasked() = callsPerTurn != null && !REMEMBER.containsMatchIn(session.latestUserText())

    private suspend fun hidden(): Set<String> = if (memoryUnasked()) setOf(ToolNames.MEMORY) else emptySet()

    private suspend fun refusal(call: SessionEntry.ToolCall): String? = if (call.name == ToolNames.MEMORY && memoryUnasked()) MEMORY_UNASKED else null

    private fun chatAttributes() = mapOf<String, Any>("gen_ai.operation.name" to "chat", "gen_ai.provider.name" to provider, "gen_ai.request.model" to model)

    private fun TraceSpan.finished(event: ModelEvent.Finished) {
        set("gen_ai.response.model", model)
        set("gen_ai.response.finish_reasons", listOf(event.reason.name.lowercase()))
        event.usage?.inputTokens?.let { set("gen_ai.usage.input_tokens", it) }
        event.usage?.outputTokens?.let { set("gen_ai.usage.output_tokens", it) }
    }
}

/** Small models save facts they were asked about; they may write Memory only when the user asks them to remember something. */
internal val REMEMBER = Regex("""(?i)\b(remember|memori[sz]e|don'?t forget|keep in mind|note (that|down)|save (that|this)|recuerda|acu[eé]rdate|no olvides|apunta|guarda)""")
internal const val MEMORY_UNASKED = "Only save to Memory when the user asks you to remember something. Answer the user instead."
