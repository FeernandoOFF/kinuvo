package kinuvo.harness.builtin

import kinuvo.sources.Sources
import kinuvo.harness.modelText
import kinuvo.harness.Agent
import kinuvo.harness.SessionStorage
import kinuvo.harness.builtin.tools.toDescriptor
import kinuvo.harness.ToolProvider
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.ToolCallId
import kinuvo.protocol.session.SessionEntryIdentity
import kinuvo.protocol.session.identity
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kinuvo.harness.ModelProfile
import kinuvo.harness.PromptStyle
import kinuvo.harness.liveVoiceInstructions

internal class RunSession(
    private val agent: Agent,
    private val store: SessionStorage,
    private val sessionId: SessionId,
    private val runId: RunId,
    private val model: AgentModel,
    provider: ToolProvider,
    private val kind: RequestKind,
    sources: Sources,
    private val contextTokens: Int?,
    private val latestTurnOnly: Boolean,
    val profile: ModelProfile,
    val emit: suspend (AgentEvent) -> Unit,
    private val voice: Boolean = false,
    private val steering: suspend () -> List<SessionEntry> = { emptyList() },
) {
    val specs = provider.advertised
    val tools = specs.map { it.toDescriptor() }
    val messages = SessionMessages(model, tools.any { it.name == ToolNames.GENERATE_IMAGE })
    private val callablePaging = provider.tools.filter { it.paging }.map { it.name }.toSet()
    private val identities = provider.tools.associate { it.name to it.identity }
    fun toolName(name: String) = name.takeIf { it in identities } ?: "unknown"
    private var instructions = ""
    private var request = 0
    var messageId = ""
        private set
    val response = StreamResponse { identities[it] }
    val calls get() = response.calls
    val requests = ModelRequests(agent.config, { if (compressing) RequestKind.Compaction else kind }, sources) {
        append(SessionEntry.Measurement(it))
    }
    private var responseSaved = true
    private val startedCalls = mutableSetOf<ToolCallId>()
    private var compressing = false
    private val budget = (contextTokens ?: model.model.contextLength?.toInt())?.let { it - minOf(4096, it / 4) }
    private var compressionSkipped = false
    private val logger = KotlinLogging.logger("kinuvo.context")
    private val threshold = minOf(agent.config.compactAtTokens, budget ?: Int.MAX_VALUE)

    private fun compressionStrategyBudget() = (budget ?: 24_576) - instructions.length / 4

    private val wakeReports = mutableMapOf<SessionEntryIdentity, SessionEntry.ToolReport>()

    /** Drains steering and returns the history the model sees, with the note of earlier questions small models get. */
    private suspend fun history(): Pair<List<SessionEntry>, String?> {
        withContext(NonCancellable) {
            val steered = steering()
            if (steered.isNotEmpty()) {
                val savedReports = store.entries(agent.id, sessionId).filterIsInstance<SessionEntry.ToolReport>()
                steered.forEach { entry ->
                    if (entry is SessionEntry.ToolReport && entry.children.isNotEmpty()) {
                        val saved = savedReports.firstOrNull { it.children.containsAll(entry.children) }
                        wakeReports[requireNotNull((saved ?: entry).identity())] = entry
                        if (saved == null) append(entry)
                    } else append(entry)
                }
            }
        }
        val entries = store.entries(agent.id, sessionId)
        instructions = if (profile.prompt == PromptStyle.Full) entries.filterIsInstance<SessionEntry.Started>().firstOrNull()?.instructions.orEmpty() else ""
        if (voice) instructions += "\n\n$liveVoiceInstructions"
        val active = entries.activeHistory().withoutBlockedRepeats().map { wakeReports[it.identity()] ?: it }
        val wakeIds = wakeReports.values.map { requireNotNull(it.identity()) }.toSet()
        val history = if (latestTurnOnly) active.latestTurn(wakeIds) else active
        val missingWakes = wakeReports.values.filter { wake -> active.none { it.identity() == wake.identity() } }
        return (history + missingWakes).recentScreens() to earlierQuestions(entries.activeHistory())
    }

    /** The next chat request: the model's view of the log, Result-limited, with the earlier-questions note after the leading context. */
    suspend fun request(): ChatRequest {
        val (history, note) = history()
        val items = messages.limited(history, profile.resultLimits, callablePaging).filter { messages.renders(it.sent) }
        if (note == null) return ChatRequest(instructions, items)
        val at = items.indexOfFirst { !it.sent.system() }.let { if (it < 0) items.size else it }
        return ChatRequest(instructions, items.take(at) + ChatItem(SessionEntry.Context(note)) + items.drop(at))
    }

    suspend fun needsCompaction(request: ChatRequest): Boolean {
        val size = estimate(request)
        if (size <= threshold || compressionSkipped && (budget == null || size <= budget)) return false
        val older = older(request.items)
        if (budget != null && size > budget) {
            val fixed = request.copy(items = request.items.filter { item -> older.none { it === item } })
            val fixedSize = estimate(fixed)
            check(fixedSize <= budget) { "Instructions, Memory, tools and the current request exceed this model's context window. ${diagnostics(fixed.items.map { it.original }, fixedSize)}" }
        }
        // Summarizing a short exchange usually grows it. The hard input budget still applies.
        if (older.isNotEmpty() && (budget != null && size > budget || older.map { it.original }.estimatedTokens("") >= 512)) return true
        check(budget == null || size <= budget) { "The current request and tools exceed this model's context window. ${diagnostics(request.items.map { it.original }, size)} Shorten instructions, Memory or tool context, or select a larger model." }
        return false
    }

    /**
     * Compaction as a loop step: the older part of [request] is summarized through [summarize] in bounded chunks and replaced by the
     * summary, which is logged with the exact history it stands for. A summary that doesn't reduce the request is dropped.
     */
    suspend fun compact(request: ChatRequest, summarize: suspend (String, List<SessionEntry>) -> String): ChatRequest {
        val active = store.entries(agent.id, sessionId).activeHistory().activations()
        val existing = request.items.mapNotNull { it.original as? SessionEntry.Activation }.map { it.name }.toSet()
        val items = request.items + active.filterNot { it.name in existing }.map { ChatItem(it) }
        val older = older(items)
        check(older.isNotEmpty()) { "The current request and tools exceed this model's context window. Shorten the request or select a larger model." }
        compressing = true
        val summary = try {
            var remaining = transcript(messages.messages(older.map { it.sent }))
            var summary: String? = null
            // Reserve space for the summary request and message framing.
            val chars = (compressionStrategyBudget() - 512) * 4
            check(chars > 0) { "The model's context window is too small for Compaction" }
            do {
                val available = chars - (summary?.length ?: 0)
                check(available > 0) { "Compaction summary exceeds the model's context budget" }
                val chunk = remaining.takeWhole(available)
                remaining = remaining.drop(chunk.length)
                summary = summarize(request.instructions, listOfNotNull(summary?.let { SessionEntry.AssistantMessage(it) }) +
                    SessionEntry.UserMessage(chunk) + SessionEntry.UserMessage(SUMMARIZE))
            } while (remaining.isNotEmpty())
            summary.orEmpty()
        } finally { compressing = false }
        check(summary.isNotBlank()) { "Compaction produced an empty summary" }
        val result = ChatRequest(request.instructions, items.filter { it.sent.system() } + ChatItem(SessionEntry.AssistantMessage(summary)) +
            items.filter { item -> !item.sent.system() && older.none { it === item } })
        val before = estimate(request)
        val after = estimate(result)
        if (after >= before && (budget == null || before <= budget)) {
            compressionSkipped = true
            return request
        }
        check(after < before) { "Compaction did not reduce the context. ${diagnostics(request.items.map { it.original }, before)}" }
        check(budget == null || after <= budget) { "Compaction could not fit this request and tools in the model's context window. ${diagnostics(result.items.map { it.original }, after)}" }
        append(SessionEntry.Compaction(summary, result.items.map { it.original }))
        emit(AgentEvent.Compacted(summary))
        return result
    }

    /** Before the current request and its tool exchange: what Compaction may summarize. */
    private fun older(items: List<ChatItem>): List<ChatItem> {
        val userAt = items.indexOfLast { it.sent is SessionEntry.UserMessage }
        var exchangeAt = items.indexOfLast { it.sent is SessionEntry.ToolCall }
        if (exchangeAt <= userAt) exchangeAt = items.size
        else while (exchangeAt > userAt + 1 && items[exchangeAt - 1].sent.let { it is SessionEntry.AssistantMessage || it is SessionEntry.ToolCall || it is SessionEntry.Reasoning }) exchangeAt--
        return items.filterIndexed { index, item -> !item.sent.system() && index != userAt && index < exchangeAt }
    }

    private suspend fun estimate(request: ChatRequest): Int {
        // What the provider is sent: e.g. tool-result images are dropped for a model without an attachment reader.
        val prompt = messages.request(request.instructions, request.history)
        val size = model.estimateTokens?.invoke(prompt, tools) ?: messages.estimatedEntries(prompt.messages).estimatedTokens(request.instructions, tools)
        logger.debug { diagnostics(request.items.map { it.original }, size) }
        return size
    }

    private fun earlierQuestions(history: List<SessionEntry>): String? {
        val count = profile.history.earlierQuestions
        if (!latestTurnOnly || count <= 0) return null
        val asked = history.filterIsInstance<SessionEntry.UserMessage>().dropLast(1).takeLast(count)
            .map { it.modelText.trim().takeWhole(120) }.filter { it.isNotEmpty() }
        return asked.takeIf { it.isNotEmpty() }?.joinToString("\n", "Earlier in this conversation the user asked (for context only; answer the latest message):\n") { "- $it" }
    }

    suspend fun startRequest() {
        if (!compressing) {
            messageId = "$runId-${request++}"
            response.messageId = messageId
            responseSaved = false
        }
    }

    suspend fun saveResponse() = withContext(NonCancellable) {
        if (responseSaved) return@withContext
        responseSaved = true
        response.reasoning.forEach { append(it) }
        if (response.text.isNotEmpty()) append(SessionEntry.AssistantMessage(
            if (response.success) text() else "${text()}\n\n[interrupted]", messageId))
        requests.finish(response.success)
        calls.forEach { append(it) }
    }

    fun text() = response.text.toString()

    suspend fun latestUserText(): String = store.entries(agent.id, sessionId).lastOrNull { it is SessionEntry.UserMessage }?.let { (it as SessionEntry.UserMessage).text }.orEmpty()

    suspend fun append(entry: SessionEntry) = withContext(NonCancellable) { store.append(agent.id, sessionId, entry) }

    fun toolStarted(id: ToolCallId) { startedCalls += id }

    suspend fun closePending(reason: String, unstarted: String, notify: suspend (AgentEvent) -> Unit) = withContext(NonCancellable) {
        val all = store.entries(agent.id, sessionId)
        val answered = all.filterIsInstance<SessionEntry.ToolResult>().map { it.id }.toSet()
        val pending = all.filterIsInstance<SessionEntry.ToolCall>().filter { it.parent == null && it.id !in answered }
        val results = pending.map {
            SessionEntry.ToolResult(it.id, it.name, if (it.id in startedCalls) reason else unstarted, isError = true, identity = it.identity)
                .also { append(it) }
        }
        pending.zip(results).forEach { (call, result) ->
            if (call.id !in startedCalls) notify(AgentEvent.ToolCallStart(call.id, call.name, call.args, call.identity))
            notify(AgentEvent.ToolCallResult(result.id, result.output, result.isError, result.identity))
        }
    }

    private fun diagnostics(history: List<SessionEntry>, total: Int): String {
        val context = history.filterIsInstance<SessionEntry.Context>().sumOf { it.content.length } / 4
        val toolTokens = emptyList<SessionEntry>().estimatedTokens("", tools)
        val conversation = history.filterNot { it is SessionEntry.Context }.estimatedTokens("")
        return "Input $total tokens; budget $budget. Estimated components: instructions ${instructions.length / 4}, Memory/capabilities $context, tools $toolTokens, history $conversation."
    }
}

/** Entries the model reads as system context. */
internal fun SessionEntry.system() = this is SessionEntry.Context || this is SessionEntry.Activation || this is SessionEntry.ToolReport
