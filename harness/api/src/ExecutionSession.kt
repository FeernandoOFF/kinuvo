package kinuvo.harness

import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.Uuid

/** Implementations are native in-process, JVM ACP, or an explicitly selected remote Agent. */
interface ExecutionSession {
    val acceptsMcp: Boolean get() = false
    val capabilities: ExecutionCapabilities
    suspend fun close() {}
    /** Submits a turn, taking [steering] at safe points. */
    suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance
    suspend fun cancel()
    suspend fun respond(requestId: InteractionId, answer: InteractionAnswer): Boolean? = null
    suspend fun answer(requestId: InteractionId, answer: InteractionAnswer)
    /** Sets one harness option live; false when this session can't. */
    suspend fun setOption(optionId: String, value: String): Boolean = false
}

/** The harness confirmed that it did not accept the prompt. */
class ExecutionRejected(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Execution-owned reducer. Client disconnection never changes execution state or pending requests. */
class ExecutionState(
    val sessionId: SessionId,
    private val changed: suspend (ExecutionSnapshot) -> Unit = {},
    initial: ExecutionSnapshot = ExecutionSnapshot(sessionId),
    val generation: String = Uuid.random().toString(),
    private val sink: ExecutionSink? = null,
    val store: RunStore? = null,
    val policyCeiling: suspend () -> PolicyCeiling = { error("Remote needs the originating Policy constraints") },
) {
    private val lock = Mutex()
    private var state = initial
    private var live = LiveState()
    private var toolStarted = false
    private var delegatedStarted = 0
    private val resolved = mutableSetOf<InteractionId>()

    suspend fun snapshot(): ExecutionSnapshot = lock.withLock { state }

    suspend fun hasStartedTool(): Boolean = lock.withLock { toolStarted }

    /** Top-level tool calls started through a [boundSink] marked `delegated` in this generation; unlike [hasStartedTool] a new run does not reset it. */
    suspend fun delegatedToolCount(): Int = lock.withLock { delegatedStarted }

    /** Prompt acceptance has no completion semantics. */
    suspend fun reference(id: String?) = lock.withLock { requireActive(); state = state.copy(externalSessionId = id); changed(state) }

    suspend fun begin() = lock.withLock {
        check(state.phase == ExecutionPhase.Idle) { "Execution is not idle" }
        toolStarted = false
        state = state.copy(phase = ExecutionPhase.Running, stopReason = null)
        changed(state)
    }

    suspend fun accepted() = lock.withLock {
        check(state.phase != ExecutionPhase.Lost) { "Execution connection was lost" }
    }

    suspend fun update(phase: ExecutionPhase, stopReason: String? = null) = lock.withLock {
        check(state.phase != ExecutionPhase.Lost) { "Resume must establish a new execution generation" }
        state = state.copy(phase = phase, stopReason = if (phase == ExecutionPhase.Idle) stopReason else null)
        changed(state)
    }

    suspend fun replaceMessages(messages: List<ExecutionMessage>) = lock.withLock { requireActive(); state = state.copy(messages = messages); changed(state) }

    suspend fun message(message: ExecutionMessage) = lock.withLock {
        requireActive()
        val messages = state.messages.toMutableList()
        val index = messages.indexOfFirst { it.id == message.id }
        if (index < 0) messages.add(message) else messages[index] = message
        state = state.copy(messages = messages)
        changed(state)
    }

    suspend fun request(request: PendingInteraction) = lock.withLock {
        check(state.phase != ExecutionPhase.Lost) { "Execution connection was lost" }
        if (request.id !in resolved && state.pending.none { it.id == request.id }) {
            state = state.copy(pending = state.pending + request)
            val event = AgentEvent.InteractionRequested(request)
            live = live.on(event)
            sink?.publish(event)
            changed(state)
        }
    }

    /** Claims a response exactly once, even if several reconnected clients answer. */
    suspend fun resolve(id: InteractionId): Boolean = lock.withLock {
        if (state.phase == ExecutionPhase.Lost || state.pending.none { it.id == id } || !resolved.add(id)) false
        else {
            state = state.copy(pending = state.pending.filterNot { it.id == id })
            val event = AgentEvent.InteractionResolved(id)
            live = live.on(event)
            sink?.publish(event)
            changed(state)
            true
        }
    }

    /** The caller must drain/revoke this generation before installing its replacement. [delegated] marks the Kinuvo MCP endpoint's sink, whose top-level starts [delegatedToolCount] counts. */
    fun boundSink(expectedGeneration: String = generation, delegated: Boolean = false): ExecutionSink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) {
            lock.withLock {
                requireActive(expectedGeneration)
                val target = checkNotNull(sink) { "Execution sink is not attached" }
                if (event is AgentEvent.RunFinished || event is AgentEvent.RunError)
                    check(live.entries.isEmpty()) { "Commit output before publishing completion" }
                if (event is AgentEvent.ToolCallStart) { toolStarted = true; if (delegated && event.rootToolCallId == null) delegatedStarted++ }
                val next = live.on(event)
                target.publish(event)
                live = next
                if (event is AgentEvent.ExecutionPhaseChanged) state = state.copy(phase = event.phase)
            }
        }

        override suspend fun commit(entries: List<SessionEntry>) = lock.withLock {
            requireActive(expectedGeneration)
            checkNotNull(sink) { "Execution sink is not attached" }.commit(entries)
            entries.forEach { live = live.on(it) }
        }
    }

    suspend fun committed(entries: List<SessionEntry>) = lock.withLock { entries.forEach { live = live.on(it) } }

    suspend fun live(): LiveState = lock.withLock { live }

    private fun requireActive(expectedGeneration: String = generation) {
        check(expectedGeneration == generation) { "Stale execution generation" }
        check(state.phase != ExecutionPhase.Lost) { "Execution connection was lost" }
    }

    suspend fun lost() = lock.withLock {
        val event = AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost)
        state = state.copy(phase = ExecutionPhase.Lost, pending = emptyList(), stopReason = null)
        live = live.on(event)
        sink?.publish(event); changed(state)
    }
}
