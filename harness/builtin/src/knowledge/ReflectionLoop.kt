package kinuvo.harness.builtin.knowledge

import kinuvo.harness.Agent
import kinuvo.harness.ModelChoice
import kinuvo.harness.ModelSelection
import kinuvo.harness.builtin.AgentModel
import kinuvo.harness.builtin.modelClient
import kinuvo.harness.ModelError
import kinuvo.harness.ModelEvent
import kinuvo.harness.ModelRequest
import kinuvo.harness.ReflectionStep
import kinuvo.harness.ReflectionTurn
import kinuvo.harness.ToolSpec
import kinuvo.harness.ToolTurn
import kinuvo.harness.builtin.ANSWER_NOW
import kinuvo.harness.builtin.AgentTracing
import kinuvo.harness.builtin.ModelFailure
import kinuvo.harness.builtin.ModelRequests
import kinuvo.harness.builtin.RequestLimitReached
import kinuvo.harness.builtin.RunTrace
import kinuvo.harness.builtin.SEARCHED
import kinuvo.harness.builtin.StreamResponse
import kinuvo.harness.builtin.TokenUsageCapture
import kinuvo.harness.builtin.ToolCalls
import kinuvo.harness.builtin.TraceSpan
import kinuvo.harness.builtin.canonical
import kinuvo.harness.builtin.chatAttributes
import kinuvo.harness.builtin.finished
import kinuvo.harness.builtin.searchWords
import kinuvo.harness.builtin.similarSearch
import kinuvo.harness.builtin.span
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.usage.RequestKind
import kinuvo.sources.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Requests and tool calls one Reflection stage may make, as Koog's default iteration limit counted them. */
internal const val STAGE_ITERATIONS = 50

/** Runs each of [turn]'s stages as its own run on [model]; the Server owns what each stage may call. */
suspend fun runReflection(turn: ReflectionTurn, model: ModelChoice, sessionId: SessionId, tracing: AgentTracing?, sources: Sources) {
    val agent = model.agent
    for (stage in turn.stages) {
        val runId = RunId(sources.ids.next())
        val trace = tracing?.run(agent.id, sessionId, runId, RequestKind.Reflection) ?: RunTrace.None
        try {
            trace.span("invoke_agent ${agent.id.value}", null, mapOf("gen_ai.operation.name" to "invoke_agent", "gen_ai.agent.id" to agent.id.value,
                "gen_ai.conversation.id" to sessionId.value, "gen_ai.provider.name" to agent.config.provider, "gen_ai.request.model" to model.selection.config.model)) { root ->
                val step = turn.prepare(stage)
                if (step != null) withContext(TokenUsageCapture()) { ReflectionLoop(turn, model, step, sources, trace, root).run() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            turn.failed(if (e is StageLimitReached) "$stage stopped at the iteration limit" else e.message ?: e.toString())
        } finally {
            withContext(NonCancellable) { trace.close() }
        }
    }
}

/** [runReflection] as [agent] on [model] directly, without a [kinuvo.harness.Models] choice. */
suspend fun runReflection(turn: ReflectionTurn, agent: Agent, model: AgentModel, sessionId: SessionId, tracing: AgentTracing?, sources: Sources) =
    runReflection(turn, ModelChoice(agent, ModelSelection(agent.config.copy(model = model.model.id), null), model.modelClient()), sessionId, tracing, sources)

internal class StageLimitReached : IllegalStateException()

/** One Reflection stage on the model's client: request, run each call through the stage's gate, until the model answers. */
internal class ReflectionLoop(
    private val turn: ReflectionTurn,
    private val model: ModelChoice,
    private val step: ReflectionStep,
    sources: Sources,
    private val trace: RunTrace = RunTrace.None,
    private val parent: TraceSpan? = null,
) {
    private val id = model.selection.config.model
    private val provider = model.agent.config.provider
    private val requests = ModelRequests(model.agent.config, { RequestKind.Reflection }, sources) { turn.measured(it) }
    private val response = StreamResponse()
    private val calls = ToolCalls(step.tools, step.gate, ToolTurn())
    private val callable = step.tools.tools.map { it.name }.toSet()
    private val history = mutableListOf<SessionEntry>(SessionEntry.UserMessage(step.request))
    private val searches = mutableMapOf<String, MutableList<Set<String>>>()
    private val failed = mutableSetOf<Pair<String, String>>()
    private var forceAnswer = false
    private var repeats = 0
    private var steps = 0

    suspend fun run() {
        while (true) {
            val pending = respond()
            if (pending.isEmpty()) return
            pending.forEach { execute(it) }
        }
    }

    private fun checkRepeats() = check(repeats < 2) { "Stopped: the model kept repeating a tool call that failed" }

    private fun step() { if (++steps > STAGE_ITERATIONS) throw StageLimitReached() }

    private suspend fun respond(): List<SessionEntry.ToolCall> {
        checkRepeats()
        step()
        val answering = forceAnswer
        try {
            if (answering) stream(emptyList(), listOf(SessionEntry.Context(ANSWER_NOW))) else stream(step.tools.advertised, emptyList())
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { if (answering) throw RequestLimitReached() else throw e }
        if (answering && response.calls.isNotEmpty()) throw RequestLimitReached()
        history += response.reasoning
        if (response.text.isNotEmpty()) history += SessionEntry.AssistantMessage(response.text.toString())
        history += response.calls
        return response.calls
    }

    private suspend fun stream(tools: List<ToolSpec>, notes: List<SessionEntry>) {
        response.reset()
        requests.start()
        var success = false
        try {
            trace.span("chat $id", parent, chatAttributes(provider, id)) { span ->
                model.client.stream(ModelRequest(id, "", history + notes, tools)).collect { event ->
                    requests.event(event)
                    response.event(event)
                    if (event is ModelEvent.Finished) span.finished(id, event)
                }
                response.failure?.let { throw it }
                if (!response.success) throw ModelFailure(ModelError.Incomplete("The model's stream ended without a finish"))
            }
            success = true
        } finally {
            withContext(NonCancellable) { requests.finish(success) }
        }
    }

    private suspend fun execute(call: SessionEntry.ToolCall) {
        checkRepeats()
        step()
        val key = call.name to canonical(call.args)
        val name = call.name.takeIf { it in callable } ?: "unknown"
        val result = trace.span("execute_tool $name", parent, mapOf("gen_ai.operation.name" to "execute_tool", "gen_ai.tool.name" to name,
            "gen_ai.tool.type" to "function", "gen_ai.tool.call.id" to call.id.value), failure = { if (it.isError) "tool_error" else null }) {
            decide(call, key)
        }
        if (result.isError) {
            failed += key
            turn.failed(result.output)
        }
        history += result
    }

    private suspend fun decide(call: SessionEntry.ToolCall, key: Pair<String, String>): SessionEntry.ToolResult {
        val search = calls.search(call.name, call.args)
        if (key in failed && !search) {
            repeats++
            return SessionEntry.ToolResult(call.id, call.name, "This exact call already failed. Don't repeat it; try something else.", isError = true)
        }
        val query = if (search) searchWords(call.args) else emptySet()
        val previous = searches.getOrPut(call.name) { mutableListOf() }
        if (query.isNotEmpty() && previous.any { similarSearch(it, query) }) {
            forceAnswer = true
            return SessionEntry.ToolResult(call.id, call.name, SEARCHED, isError = false, identity = call.identity)
        }
        if (query.isNotEmpty()) previous += query
        return calls.call(call)
    }
}
