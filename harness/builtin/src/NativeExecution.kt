package kinuvo.harness.builtin

import kinuvo.protocol.approval.InteractionId
import co.touchlab.stately.collections.ConcurrentMutableMap
import kinuvo.harness.AgentConfig
import kinuvo.harness.AgentRunner
import kinuvo.harness.NativeHarness
import kinuvo.harness.NativeHarnessHost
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
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessSink
import kinuvo.harness.CallingRun
import kinuvo.harness.RunStore
import kinuvo.harness.SessionStorage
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
import kinuvo.protocol.session.RunUsage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.usage.RequestMetrics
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
import kotlin.coroutines.EmptyCoroutineContext

/** Runs prompts with Kinuvo's own agent loop by [RunKind]. [models] are the sources a host registered; [modelFactory] replaces them, e.g. in tests. */
class NativeExecutionFactory(
    private val host: NativeHarnessHost,
    private val models: () -> List<ModelSource> = { emptyList() },
    private val modelFactory: ((AgentConfig) -> AgentModel)? = null,
) : NativeHarness {
    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates.BuiltIn

    private val tracers = ConcurrentMutableMap<Path, AgentTracing>()

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession =
        NativeExecutionSession(this, host, registration.id, state, null, null)

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession =
        NativeExecutionSession(this, host, registration.id, binding.state, binding.events, binding.store)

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

    internal fun tracing(traces: Path?): AgentTracing? = traces?.let { path -> tracers.block { it.getOrPut(path) { localTracing(path) } } }

    override fun close() {
        val open = tracers.block { it.values.toList().also { _ -> it.clear() } }
        open.forEach { it.close() }
    }
}

/**
 * With a [lane] it is a ported adapter: the Session sink gets the turn's start and output, the runner's lane gets the same output and exactly
 * one end carrying the turn's usage, and the Session's writes go through the run's [store]. The turn's client terminal is the runner's to publish.
 */
private class NativeExecutionSession(private val factory: NativeExecutionFactory, private val host: NativeHarnessHost, private val agentId: AgentId, private val state: ExecutionState, private val lane: HarnessSink?, private val store: RunStore?) : ExecutionSession {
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

    /** The turn as a ported session runs it: only the turn's own start is published uninterruptibly, and its end goes to the lane alone. */
    private suspend fun runPorted(input: ExecutionInput) {
        val sink = state.boundSink()
        val runId = input.runId ?: RunId(host.sources.ids.next())
        val usage = UsageSum()
        var outcome: RunEndOutcome? = null
        var terminalSent = false
        suspend fun publish(event: AgentEvent) = withContext(NonCancellable) { sink.publish(event) }
        suspend fun finish(ended: RunEndOutcome) {
            if (terminalSent) return
            terminalSent = true
            sendFinal(HarnessEvent.TurnTerminal(runId, ended, usage.total))
        }
        try {
            // Started before composing, which loads tools and can take a while, so clients show the run right away.
            publish(AgentEvent.RunStarted(runId))
            currentCoroutineContext().ensureActive()
            sendLive(HarnessEvent.TurnStarted(runId))
            val run = try { factory.runner(host.run(agentId, state.sessionId, input).let { composed -> store?.let { composed.on(RunScopedStorage(composed.store, it, runId, usage)) } ?: composed }) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val message = e.message ?: e.toString()
                outcome = RunEndOutcome.Failed(message)
                finish(RunEndOutcome.Failed(message))
                input.onSetupFailure?.invoke(e)
                return
            }
            input.onComposed?.invoke()
            val chat = input.kind as? RunKind.Chat
            val writes = store?.let { CallingRun(runId, it) } ?: EmptyCoroutineContext
            withContext(writes) {
                run.run(state.sessionId, input.text, chat?.activation, runId, chat?.attachments.orEmpty(), chat?.voice ?: false, input.action, chat?.report, input.inputs, input.steering, input.submissionId, input.admitted)
                    .collect {
                        if (it is AgentEvent.RunStarted && it.runId == runId) return@collect
                        when {
                            it is AgentEvent.RunFinished && it.runId == runId -> outcome = if (it.cancelled) RunEndOutcome.Cancelled else RunEndOutcome.Completed
                            it is AgentEvent.RunError && it.runId == runId -> outcome = RunEndOutcome.Failed(it.message)
                            else -> { sink.publish(it); sendLive(HarnessEvent.Output(runId, it)) }
                        }
                    }
            }
        } catch (e: CancellationException) {
            outcome = RunEndOutcome.Cancelled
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
                runReflection(kind.turn, reflection.model, sessionId, factory.tracing(reflection.traces), host.sources)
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

/** What a run's requests used, from the Measurements it saved; null when it saved none. */
private class UsageSum {
    var total: RunUsage? = null
        private set

    fun add(metrics: RequestMetrics) {
        val sum = total ?: RunUsage()
        total = sum.copy(inputTokens = sum.inputTokens + (metrics.inputTokens ?: 0), outputTokens = sum.outputTokens + (metrics.outputTokens ?: 0))
    }
}

/** The Session as one run's loop sees it: its reads as they are, and its writes through the run's port, so a sealed run can't write. */
private class RunScopedStorage(private val delegate: SessionStorage, private val store: RunStore, private val runId: RunId, private val usage: UsageSum) : SessionStorage {
    override suspend fun entries(agentId: AgentId, sessionId: SessionId) = delegate.entries(agentId, sessionId)

    override suspend fun append(agentId: AgentId, sessionId: SessionId, entry: SessionEntry) {
        store.append(runId, listOf(entry))
        if (entry is SessionEntry.Measurement) usage.add(entry.metrics)
    }
}
