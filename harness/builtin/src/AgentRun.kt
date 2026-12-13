package kinuvo.harness.builtin

import kinuvo.sources.Sources
import kinuvo.protocol.session.MessageInput
import kinuvo.harness.Agent
import kinuvo.harness.AgentRunner
import kinuvo.harness.ModelProfile
import kinuvo.harness.ModelClient
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.exception.AIAgentMaxNumberOfIterationsReachedException
import ai.koog.prompt.Prompt
import kinuvo.harness.builtin.routines.routineStrategy
import kinuvo.harness.RoutineTurn
import kinuvo.harness.SessionStorage
import kinuvo.harness.builtin.tools.toDescriptor
import kinuvo.harness.ToolGate
import kinuvo.harness.ToolProvider
import kinuvo.harness.ToolTurn
import kinuvo.protocol.model.*
import kinuvo.protocol.session.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.usage.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

/** Koog's default, for each Reflection stage. */
internal const val STAGE_ITERATIONS = 50

/** One turn of an Agent, with a fresh Koog graph and a durable Session. */
class AgentRun(
    private val agent: Agent,
    private val store: SessionStorage,
    private val model: AgentModel,
    private val tools: ToolProvider,
    private val gate: ToolGate,
    private val sources: Sources,
    private val warnings: List<String> = emptyList(),
    private val context: String = "",
    private val contextTokens: Int? = null,
    private val requestKind: RequestKind = RequestKind.Chat,
    private val tracing: AgentTracing? = null,
    private val traceSessionId: SessionId? = null,
    private val routine: RoutineTurn? = null,
    private val profile: ModelProfile = ModelProfile.of(ModelTier.Frontier),
    private val client: ModelClient = model.modelClient(),
) : AgentRunner {
    override fun run(
        sessionId: SessionId,
        userText: String,
        activation: SessionEntry.Activation?,
        runId: RunId,
        attachments: List<Attachment>,
        voice: Boolean,
        action: SurfaceAction?,
        report: SessionEntry.ToolReport?,
        inputs: List<MessageInput>,
        steering: suspend () -> List<SessionEntry>,
        submissionId: String?,
        admitted: Boolean,
    ): Flow<AgentEvent> = channelFlow {
        send(AgentEvent.RunStarted(runId))
        val session = RunSession(agent, store, sessionId, runId, model, tools, requestKind, sources, contextTokens, profile.history.latestTurnOnly, profile, { send(it) }, voice = voice, steering = steering)
        var stopped = "Cancelled by user"
        var cancelled = false
        val turn = ToolTurn(
            progress = { send(it) },
            record = { session.append(it) },
            stopped = { stopped = it },
            emit = { event ->
                if (event is AgentEvent.ToolCallStart) session.toolStarted(event.toolCallId)
                if (event !is AgentEvent.ToolCallResult || session.calls.none { it.id == event.toolCallId }) send(event)
            },
        )
        val calls = ToolCalls(tools, gate, turn)
        val result: AgentEvent = try {
            withContext(NonCancellable) {
                if (context.isNotBlank() && store.entries(agent.id, sessionId).activeHistory().filterIsInstance<SessionEntry.Context>().lastOrNull()?.content != context)
                    session.append(SessionEntry.Context(context))
                if (!admitted) {
                    activation?.let { session.append(it) }
                    report?.let { session.append(it) }
                    if (routine == null && (userText.isNotBlank() || attachments.isNotEmpty() || inputs.isNotEmpty())) session.append(SessionEntry.UserMessage(userText, null, attachments, voice, submissionId = submissionId, action = action, inputs = inputs))
                }
            }
            warnings.forEach { send(AgentEvent.Warning(it)) }
            turn(session, calls, sessionId, runId, userText)
            AgentEvent.RunFinished(runId)
        } catch (e: CancellationException) {
            // Something timing out inside the run fails the turn; only stopping the run itself cancels it.
            if (e !is TimeoutCancellationException || !currentCoroutineContext().isActive) {
                cancelled = true
                throw e
            }
            stopped = "Stopped before this call could run"
            AgentEvent.RunError(runId, "This took too long and stopped; send another message to try again.")
        } catch (e: Exception) {
            stopped = "Stopped before this call could run"
            val message = if (e is AIAgentMaxNumberOfIterationsReachedException || e is RequestLimitReached)
                "The work is unfinished; send another message to continue."
            else if (e is ModelFailure) e.error.message
            else model.failure(e).message ?: e.toString()
            AgentEvent.RunError(runId, message)
        } finally {
            withContext(NonCancellable) {
                session.saveResponse()
                session.closePending(stopped, if (cancelled) "Not run: the turn was cancelled" else "Not run: the turn stopped") { event ->
                    if (cancelled) trySend(event) else send(event)
                }
            }
        }
        send(result)
    }.buffer(0)

    /** A chat turn, or a Routine's: gather its context, work through the loop, decide the outcome from the closing reply, deliver it. */
    private suspend fun turn(session: RunSession, calls: ToolCalls, sessionId: SessionId, runId: RunId, userText: String) {
        val trace = tracing?.run(agent.id, traceSessionId ?: sessionId, runId, requestKind) ?: RunTrace.None
        try {
            trace.span("invoke_agent ${agent.id.value}", null, mapOf("gen_ai.operation.name" to "invoke_agent", "gen_ai.agent.id" to agent.id.value,
                "gen_ai.conversation.id" to (traceSessionId ?: sessionId).value, "gen_ai.provider.name" to agent.config.provider, "gen_ai.request.model" to model.model.id)) { root ->
                routine?.let { session.append(SessionEntry.UserMessage(it.message(userText), it.ref)) }
                withContext(TokenUsageCapture()) { ChatLoop(client, model.model.id, agent.config.provider, session, calls, trace, root).run() }
                routine?.let { run ->
                    run.decide(session.text())
                    val outcome = checkNotNull(run.outcome)
                    session.append(outcome)
                    if (outcome.report) run.notify(outcome)
                }
            }
        } finally { withContext(NonCancellable) { trace.close() } }
    }
}
