package kinuvo.harness.builtin

import kinuvo.protocol.approval.InteractionId
import co.touchlab.stately.collections.ConcurrentMutableMap
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.harness.AgentRunner
import kinuvo.harness.NativeHarness
import kinuvo.harness.NativeHarnessHost
import kinuvo.harness.NativeReflection
import kinuvo.harness.NativeRun
import kinuvo.harness.ModelClient
import kinuvo.harness.ModelSelection
import kinuvo.harness.builtin.knowledge.runReflection
import kinuvo.harness.builtin.plugin.ModelSource
import kinuvo.harness.ExecutionAcceptance
import kinuvo.harness.ExecutionBroker
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionState
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessSink
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.harness.RunKind
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path

/** Runs prompts with Kinuvo's own agent loop, choosing the Koog strategy by [RunKind]. [models] are the sources a host registered; [modelFactory] replaces them, e.g. in tests. */
class NativeExecutionFactory(
    private val host: NativeHarnessHost,
    private val models: () -> List<ModelSource> = { emptyList() },
    private val modelFactory: ((AgentConfig) -> AgentModel)? = null,
) : NativeHarness {
    private val tracers = ConcurrentMutableMap<Path, AgentTracing>()

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession =
        NativeExecutionSession(this, host, registration.id, state, null)

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession =
        NativeExecutionSession(this, host, registration.id, binding.state, binding.events)

    override fun runner(run: NativeRun): AgentRunner {
        val model = model(run.model)
        val client = if (modelFactory != null) model.modelClient() else KoogModelClient(model, source(run.model)::models)
        return AgentRun(run.agent, run.store, model, run.tools, run.gate, host.sources, run.warnings, run.context, run.contextTokens,
            tracing = tracing(run.traces), routine = run.routine, profile = run.profile, client = client)
    }

    internal fun model(selection: ModelSelection): AgentModel = modelFactory?.invoke(selection.config)
        ?: source(selection).model(selection.config, selection.info)

    override fun modelClient(selection: ModelSelection): ModelClient = modelFactory?.invoke(selection.config)?.modelClient()
        ?: source(selection).client(selection.config, selection.info)

    private fun source(selection: ModelSelection) =
        models().firstOrNull { it.id == selection.config.provider } ?: error("No model provider '${selection.config.provider}'")

    internal fun resolve(reflection: NativeReflection): Pair<Agent, AgentModel> =
        try { reflection.agent to model(reflection.model) }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { reflection.fallback?.let(::resolve) ?: throw e }

    internal fun tracing(traces: Path?): AgentTracing? = traces?.let { path -> tracers.block { it.getOrPut(path) { localTracing(path) } } }

    override fun close() {
        val open = tracers.block { it.values.toList().also { _ -> it.clear() } }
        open.forEach { it.close() }
    }
}

/**
 * With a [lane] it is a ported adapter: the Session sink gets what the legacy path publishes, and the runner's lane gets the turn's start,
 * its output (every sink event but the turn's own RunStarted/RunFinished/RunError) and exactly one end, which matches what the sink was given.
 */
private class NativeExecutionSession(private val factory: NativeExecutionFactory, private val host: NativeHarnessHost, private val agentId: AgentId, private val state: ExecutionState, private val lane: HarnessSink?) : ExecutionSession {
    override val capabilities = ExecutionCapabilities(cancel = true, questions = true, approvals = true)
    private var turn: Job? = null
    private val closing = Job()

    /** Returns when the turn has ended, however it ended; a stopped turn has published its [AgentEvent.RunFinished]. */
    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = execute(input)

    override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
        if (lane == null) return super.submit(input, steering)
        require(input.kind !is RunKind.Reflection) { "A Reflection doesn't run under a runner; see ADR 0049, 5b-4" }
        return execute(input.copy(steering = { input.steering() + steering.drain() }))
    }

    private suspend fun execute(input: ExecutionInput): ExecutionAcceptance = coroutineScope {
        val job = launch { if (lane == null) run(input) else runPorted(input) }
        turn = job
        try { job.join() } finally { turn = null }
        ExecutionAcceptance()
    }

    override suspend fun cancel() { turn?.cancel() }

    /** Releases a lane send that a full lane is holding, so a stopped turn can finish. */
    override suspend fun close() { closing.cancel() }

    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {
        error("The built-in harness answers its pending requests through its Server")
    }

    /** A send the turn's cancellation interrupts; a lane that fails drops the event, it never fails the turn. */
    private suspend fun sendLive(event: HarnessEvent) {
        val target = lane ?: return
        try { target.emit(event) }
        catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
        catch (e: Exception) { /* dropped */ }
    }

    /** A send only [close] interrupts, for what a stopped turn still owes the lane. */
    private suspend fun sendFinal(event: HarnessEvent) {
        val target = lane ?: return
        try { withContext(closing) { target.emit(event) } }
        catch (e: CancellationException) { /* released by close */ }
        catch (e: Exception) { /* dropped */ }
    }

    /** The turn as a ported session runs it: only the turn's own start and end are published uninterruptibly, so a stop can't split a delivery from what the lane is told. */
    private suspend fun runPorted(input: ExecutionInput) {
        val sink = state.boundSink()
        val runId = input.runId ?: RunId(host.sources.ids.next())
        var sinkDone = false
        var outcome: RunEndOutcome? = null
        var terminalSent = false
        suspend fun publish(event: AgentEvent) = withContext(NonCancellable) { sink.publish(event) }
        // The flag is set inside the uninterruptible block: withContext rethrows a stop that arrived meanwhile once it returns.
        // Nothing cancels this block, so a CancellationException out of the sink is the sink's own: the turn failed, it wasn't stopped.
        suspend fun complete(event: AgentEvent, ended: RunEndOutcome) = withContext(NonCancellable) {
            try { sink.publish(event) }
            catch (e: CancellationException) {
                sinkDone = true
                outcome = ended
                throw IllegalStateException("The Session sink was cancelled while it took the turn's completion", e)
            }
            sinkDone = true
            outcome = ended
        }
        suspend fun finish(ended: RunEndOutcome) {
            if (terminalSent) return
            terminalSent = true
            sendFinal(HarnessEvent.TurnTerminal(runId, ended))
        }
        try {
            // Started before composing, which loads tools and can take a while, so clients show the run right away.
            publish(AgentEvent.RunStarted(runId))
            currentCoroutineContext().ensureActive()
            sendLive(HarnessEvent.TurnStarted(runId))
            val run = try { factory.runner(host.run(agentId, state.sessionId, input)) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val failed = input.onSetupFailure
                val message = e.message ?: e.toString()
                complete(if (failed != null) AgentEvent.RunFinished(runId, cancelled = true) else AgentEvent.RunError(runId, message), RunEndOutcome.Failed(message))
                finish(RunEndOutcome.Failed(message))
                failed?.invoke(e)
                return
            }
            input.onComposed?.invoke()
            val chat = input.kind as? RunKind.Chat
            run.run(state.sessionId, input.text, chat?.activation, runId, chat?.attachments.orEmpty(), chat?.voice ?: false, input.action, chat?.report, input.inputs, input.steering, input.submissionId, input.admitted)
                .collect {
                    if (it is AgentEvent.RunStarted && it.runId == runId) return@collect
                    when {
                        it is AgentEvent.RunFinished && it.runId == runId -> complete(it, if (it.cancelled) RunEndOutcome.Cancelled else RunEndOutcome.Completed)
                        it is AgentEvent.RunError && it.runId == runId -> complete(it, RunEndOutcome.Failed(it.message))
                        else -> { sink.publish(it); sendLive(HarnessEvent.Output(runId, it)) }
                    }
                }
        } catch (e: CancellationException) {
            if (!sinkDone) {
                outcome = RunEndOutcome.Cancelled
                complete(AgentEvent.RunFinished(runId, cancelled = true), RunEndOutcome.Cancelled)
            }
            throw e
        } catch (e: Exception) {
            if (outcome == null) outcome = RunEndOutcome.Failed(e.message ?: e.toString())
            throw e
        } finally {
            finish(outcome ?: RunEndOutcome.Completed)
        }
    }

    private suspend fun run(input: ExecutionInput) {
        val sessionId = state.sessionId
        when (val kind = input.kind) {
            is RunKind.Reflection -> {
                val reflection = host.reflection(agentId, sessionId)
                val (agent, model) = factory.resolve(reflection)
                runReflection(kind.turn, agent, model, sessionId, factory.tracing(reflection.traces), host.sources)
            }
            is RunKind.Chat, is RunKind.Routine -> {
                val sink = state.boundSink()
                val runId = input.runId ?: RunId(host.sources.ids.next())
                // Started before composing, which loads tools and can take a while, so clients show the run right away.
                sink.publish(AgentEvent.RunStarted(runId))
                val run = try { factory.runner(host.run(agentId, sessionId, input)) }
                catch (e: CancellationException) {
                    withContext(NonCancellable) { sink.publish(AgentEvent.RunFinished(runId, cancelled = true)) }
                    throw e
                }
                catch (e: Exception) {
                    val failed = input.onSetupFailure
                    if (failed != null) {
                        sink.publish(AgentEvent.RunFinished(runId, cancelled = true))
                        failed(e)
                    } else sink.publish(AgentEvent.RunError(runId, e.message ?: e.toString()))
                    return
                }
                input.onComposed?.invoke()
                val chat = input.kind as? RunKind.Chat
                try {
                    run.run(sessionId, input.text, chat?.activation, runId, chat?.attachments.orEmpty(), chat?.voice ?: false, input.action, chat?.report, input.inputs, input.steering, input.submissionId, input.admitted)
                        .collect { if (it !is AgentEvent.RunStarted || it.runId != runId) sink.publish(it) }
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { sink.publish(AgentEvent.RunFinished(runId, cancelled = true)) }
                    throw e
                }
            }
        }
    }
}
