package kinuvo.testing.server

import kinuvo.protocol.approval.InteractionId
import kinuvo.harness.ExecutionAcceptance
import kinuvo.harness.ExecutionBroker
import kinuvo.harness.HarnessEvent
import kinuvo.harness.HarnessSink
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionState
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.execution.ExecutionProbe
import kinuvo.protocol.execution.ExecutionReadiness
import kinuvo.protocol.execution.ExternalApprovalOption
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.approval.Question
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * An installed external harness, as the Server's real execution registry sees it: [connection] is online once probed and
 * every Session opened on it is a [FakeExternalSession] that answers each prompt by running [turn]. [capabilities] are
 * what its Sessions report, e.g. the file types attachments may have.
 */
class FakeHarness(
    val id: String = "fake",
    val name: String = "Fake harness",
    val capabilities: ExecutionCapabilities = ExecutionCapabilities(cancel = true, questions = true, approvals = true),
    /** Option values the fake refuses to set. */
    val refusedOptions: Set<String> = emptySet(),
    command: List<String> = listOf("fake-harness"),
    private val turn: suspend FakeExternalSession.(String) -> Unit = { reply("Fake harness replied") },
) : ExecutionFactory {
    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })

    val connection = HarnessConnection(id, name, ExecutionConnection.Acp(command))
    val sessions = CopyOnWriteArrayList<FakeExternalSession>()
    val probes = AtomicInteger()
    /** The native reference each open was asked to resume; null opens a fresh native session. */
    val opened = CopyOnWriteArrayList<String?>()
    /** Opens left to fail, e.g. to test a fresh session that can't start. */
    val failingOpens = AtomicInteger()
    /** Each open takes the next gate, if any, and waits for it, e.g. to test what happens while an open is in flight. */
    val openGates = java.util.concurrent.ConcurrentLinkedQueue<kotlinx.coroutines.CompletableDeferred<Unit>>()

    override suspend fun probe(config: HarnessConnection): ExecutionProbe {
        probes.incrementAndGet()
        return ExecutionProbe(ExecutionReadiness(true, true), title = name, version = "1.0")
    }

    override suspend fun open(
        config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope,
    ): ExecutionSession = open(state, broker, scope, null)

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession =
        open(binding.state, binding.broker, binding.scope, binding.events)

    private suspend fun open(state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope, events: HarnessSink?): ExecutionSession {
        val previous = state.snapshot().externalSessionId
        opened += previous
        openGates.poll()?.await()
        check(failingOpens.getAndUpdate { maxOf(0, it - 1) } == 0) { "Fake harness failed to open" }
        return FakeExternalSession(capabilities, state, broker, scope, events, turn, refusedOptions, previous).also {
            state.reference("fake-${sessions.size + 1}")
            sessions += it
        }
    }
}

/** Routes each connection to its [FakeHarness]. */
internal class FakeHarnesses(harnesses: List<FakeHarness>) : ExecutionFactory {
    override fun gates(config: HarnessConnection, mode: String?) = harness(config).gates(config, mode)

    private val byId = harnesses.associateBy { it.id }

    override suspend fun probe(config: HarnessConnection) = harness(config).probe(config)

    override suspend fun open(
        config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope,
    ) = harness(config).open(config, registration, state, broker, scope)

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding) =
        harness(config).open(config, registration, binding)

    private fun harness(config: HarnessConnection) = requireNotNull(byId[config.id]) { "No fake harness ${config.id}" }
}

/**
 * One Session on a [FakeHarness]. Its turn reports like a ported adapter: output goes to the Session sink and the binding's events,
 * [say] commits an assistant message, [ask] leaves a request pending until a client answers it, and the turn ends with one terminal
 * when the script returns.
 */
class FakeExternalSession internal constructor(
    override val capabilities: ExecutionCapabilities,
    private val state: ExecutionState,
    private val broker: ExecutionBroker,
    private val scope: CoroutineScope,
    /** Where a ported session reports; null for the legacy session, which only publishes to the Session sink. */
    private val events: HarnessSink?,
    private val turn: suspend FakeExternalSession.(String) -> Unit,
    private val refusedOptions: Set<String> = emptySet(),
    /** The native reference this session resumed; null when it started fresh. */
    val previous: String? = null,
) : ExecutionSession {
    private val sink = state.boundSink()
    private val turns = AtomicInteger()
    private val messages = AtomicInteger()
    private val requests = AtomicInteger()
    private var job: Job? = null
    private val running = AtomicBoolean()
    private val lost = AtomicBoolean()

    val prompts = CopyOnWriteArrayList<ExecutionInput>()
    /** Options set live, as (option, value). */
    val options = CopyOnWriteArrayList<Pair<String, String>>()

    override suspend fun setOption(optionId: String, value: String): Boolean {
        check(value !in refusedOptions) { "Refused $optionId=$value" }
        if (options.lastOrNull { it.first == optionId }?.second == value) return true
        options += optionId to value
        return true
    }

    @Volatile private var runId = RunId("${state.generation}:0")

    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
        check(events == null) { "Legacy prompt" }
        return start(input)
    }

    override suspend fun submit(input: ExecutionInput, steering: SteeringSource) = if (events == null) super.submit(input, steering) else start(input)

    private suspend fun start(input: ExecutionInput): ExecutionAcceptance {
        prompts += input
        val number = turns.incrementAndGet()
        runId = input.runId ?: RunId("${state.generation}:$number")
        running.set(true)
        job = scope.launch {
            try {
                if (events == null) output(AgentEvent.RunStarted(runId)) else events.emit(HarnessEvent.TurnStarted(runId))
                turn(input.text)
                finish("end_turn", RunEndOutcome.Completed)
            } catch (_: IllegalStateException) { /* The execution was lost or replaced mid-turn. */ }
        }
        return ExecutionAcceptance("accepted-$number")
    }

    override suspend fun cancel() {
        job?.cancelAndJoin()
        finish("cancelled", RunEndOutcome.Cancelled)
    }

    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}

    /** Commits an assistant message to the Session's transcript. */
    suspend fun say(text: String) {
        val entry = SessionEntry.AssistantMessage(text, "${state.generation}:${turns.get()}:${messages.incrementAndGet()}")
        output(AgentEvent.ExecutionEntryChanged(entry))
        sink.commit(listOf(entry))
        events?.emit(HarnessEvent.Commit(runId, listOf(entry)))
    }

    /** Drops the harness connection mid-turn. */
    suspend fun disconnect() {
        // A lost turn owes no terminal: Lost ends it.
        if (events != null) running.set(false)
        try { broker.lost() } finally { if (lost.compareAndSet(false, true)) events?.emit(HarnessEvent.Lost("Fake harness connection lost")) }
    }

    /** Same as [say]; reads as the turn's last word. */
    suspend fun reply(text: String) = say(text)

    /** Waits for a client's answer to [request], which is shown pending meanwhile. */
    suspend fun ask(request: PendingInteraction): JsonElement {
        sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.RequiresAction))
        val answer = broker.ask(request)
        sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running))
        return answer
    }

    /** Asks a form of [questions], like an `ask_user` call. */
    suspend fun askQuestions(title: String, vararg questions: Question): JsonElement {
        val id = "request-${requests.incrementAndGet()}"
        return ask(PendingInteraction.Questions(InteractionId(id), ToolCallId(id), title, questions.toList()))
    }

    /** Asks the user to pick one of [options] for [title], like a permission request. */
    suspend fun askApproval(title: String, description: String? = null, options: List<ExternalApprovalOption> = listOf(ExternalApprovalOption("allow", "Allow", "allow_once"))): JsonElement {
        val id = "request-${requests.incrementAndGet()}"
        return ask(PendingInteraction.HarnessApproval(InteractionId(id), title, description, options))
    }

    private suspend fun output(event: AgentEvent) {
        sink.publish(event)
        events?.emit(HarnessEvent.Output(runId, event))
    }

    private suspend fun finish(reason: String, outcome: RunEndOutcome) {
        if (!running.compareAndSet(true, false)) return
        if (events == null) sink.publish(AgentEvent.RunFinished(runId, outcome == RunEndOutcome.Cancelled))
        else events.emit(HarnessEvent.TurnTerminal(runId, outcome))
        state.update(ExecutionPhase.Idle, reason)
    }
}
