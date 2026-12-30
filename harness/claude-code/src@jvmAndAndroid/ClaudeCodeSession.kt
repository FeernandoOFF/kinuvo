package kinuvo.harness.claudecode

import kinuvo.harness.ExecutionAcceptance
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.ExecutionSession
import kinuvo.harness.HarnessEvent
import kinuvo.harness.StallWatch
import kinuvo.harness.unreachedCallsNotice
import kinuvo.harness.RunKind
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.harness.messageText
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.session.RunId
import kinuvo.protocol.surface.modelText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/** One CLI process for one binding generation: it runs many turns, and a replacement is a new generation owned by the runner. */
internal class ClaudeCodeSession(
    private val connection: ClaudeCodeConnection,
    private val binding: SessionBinding,
    private val own: CoroutineScope,
    previous: String?,
    private val stopTimeoutMillis: Long,
    private val requests: ClaudeCodeRequests,
    stallMillis: Long,
) : ExecutionSession {
    override val capabilities = ExecutionCapabilities(resume = true, cancel = true, approvals = true)
    override val acceptsMcp = true

    private val reducer = ClaudeCodeReducer(previous, binding.state.generation)
    private val lane = ClaudeCodeLane(binding, ::acceptance, ::lostApplied, onFailure = { e -> own.launch { lose("Event delivery failed: ${e.message}") } })
    private val gate = Mutex()
    private val activity = StallWatch(stallMillis)
    private val submits = Mutex()
    @Volatile private var waiting: Pair<RunId, CompletableDeferred<Unit>>? = null
    private var firstPrompt = previous == null
    private var delegatedCalls = 0
    private var startedBaseline = 0

    fun start() {
        requests.notify = { run, notice ->
            if (!lane.enqueue(listOf(ClaudeCodeEffect.Emit(HarnessEvent.Commit(run, listOf(notice), written = false))))) overflow()
        }
        requests.onDelegated = { id -> gate.withLock { delegatedCalls++; perform(reducer.delegated(id)) } }
        requests.onExhausted = { own.launch { lose("Tool call ids were exhausted") } }
        lane.start(binding.scope)
        own.launch { collect() }
        own.launch { activity.watch(::excused, ::stopStalled) }
    }

    private suspend fun excused() = gate.withLock { !reducer.busy || reducer.stopping != null || reducer.usingTool } || binding.state.snapshot().pending.isNotEmpty()

    /** Ends a turn that went quiet, as a Stop would, after saying why. */
    private suspend fun stopStalled() {
        gate.withLock { perform(reducer.stalled("Claude Code showed nothing for ${activity.limit}, so the turn was stopped. Send a message to continue.")) }
        cancel()
    }

    override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
        val run = input.runId ?: throw ExecutionRejected("A run id is required")
        val text = prompt(input)
        return submits.withLock {
            try {
                connection.verifyHooks()
                connection.verifySettings()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lose("The profile check failed: ${e.message}")
                throw ExecutionRejected("The Claude Code connection was lost", e)
            }
            val accepted = CompletableDeferred<Unit>()
            val claudeRun = ClaudeCodeRun(run, input.kind, input.mcp)
            gate.withLock {
                if (reducer.isLost) throw ExecutionRejected("The Claude Code connection was lost")
                if (reducer.busy) throw ExecutionRejected("The harness is already running a turn")
                waiting = run to accepted
                requests.begin(claudeRun)
                delegatedCalls = 0
                startedBaseline = binding.state.delegatedToolCount()
                perform(reducer.reserve(run))
            }
            try {
                currentCoroutineContext().ensureActive()
            } catch (e: CancellationException) {
                withContext(NonCancellable) { gate.withLock { perform(reducer.abandoned()) } }
                throw e
            }
            withContext(NonCancellable) {
                installMcp(input, claudeRun)
                val initial = firstPrompt
                firstPrompt = false
                val sessionId = gate.withLock { reducer.sessionId }.orEmpty()
                val failure = try { connection.sendUserInput(withInstructions(text, input.instructions, initial), sessionId); null } catch (e: Exception) { e }
                if (failure != null) {
                    lose("Writing the turn failed: ${failure.message}")
                    throw IllegalStateException("The turn may have reached Claude Code; its connection was lost", failure)
                }
                gate.withLock { perform(reducer.written()) }
                activity.beat()
            }
            accepted.await()
            ExecutionAcceptance()
        }
    }

    private suspend fun installMcp(input: ExecutionInput, claudeRun: ClaudeCodeRun) {
        try {
            connection.replaceMcp(input.mcp)
            claudeRun.mcpAcknowledged = true
        } catch (e: ClaudeCodeMcpRefused) {
            if (e.mayBeApplied) lose(e.message.orEmpty()) else gate.withLock { perform(reducer.abandoned()) }
            throw ExecutionRejected(e.message ?: "The MCP servers were refused", e)
        } catch (e: ClaudeCodeLostException) {
            lose(e.message.orEmpty())
            throw ExecutionRejected("The Claude Code connection was lost", e)
        } catch (e: ClaudeCodeTimeoutException) {
            lose(e.message.orEmpty())
            throw ExecutionRejected("Claude Code did not answer the MCP servers request", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lose("Installing the MCP servers failed: ${e.message}")
            throw ExecutionRejected("The MCP servers could not be installed", e)
        }
    }

    override suspend fun cancel() {
        val watched = gate.withLock {
            val first = reducer.stopping == null
            requests.cancel()
            perform(reducer.stop())
            reducer.stopping.takeIf { first }
        }
        watched?.let { run ->
            own.launch {
                delay(stopTimeoutMillis)
                gate.withLock { perform(reducer.stopExpired(run)) }
            }
        }
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            gate.withLock { reducer.close() }
            requests.close()
            own.cancel()
            lane.close()
            try { connection.close() } finally { runCatching { binding.broker.lost() } }
            lostApplied()
        }
    }

    override suspend fun respond(requestId: InteractionId, answer: InteractionAnswer): Boolean = requests.answer(requestId, answer).also { activity.beat() }

    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {
        check(respond(requestId, answer)) { "Request is no longer pending" }
    }

    private fun prompt(input: ExecutionInput): String {
        if (input.kind !is RunKind.Chat) throw ExecutionRejected("Claude Code runs chat turns only")
        if (input.attachments.isNotEmpty()) throw ExecutionRejected("Claude Code does not take attachments yet")
        if (input.options.isNotEmpty()) throw ExecutionRejected("Claude Code has no options to set")
        val text = messageText(input.action?.modelText(input.text) ?: input.text, input.inputs)
        if (text.isBlank()) throw ExecutionRejected("Prompt is empty")
        return text
    }

    private fun withInstructions(text: String, instructions: String?, initial: Boolean) =
        if (initial && !instructions.isNullOrBlank()) "<kinuvo_context>\n$instructions\n</kinuvo_context>\n\n$text" else text

    private fun acceptance(run: RunId) { waiting?.takeIf { it.first == run }?.second?.complete(Unit) }

    private fun lostApplied() { waiting?.second?.completeExceptionally(IllegalStateException("The Claude Code connection was lost")) }

    /** A delegated call's CLI transcript is suppressed, so one that never reached the endpoint (lease ended, 401, transport error) is reported at the end of the turn. */
    private suspend fun withUnreachedCalls(effects: List<ClaudeCodeEffect>): List<ClaudeCodeEffect> {
        val index = effects.indexOfFirst { (it as? ClaudeCodeEffect.Emit)?.event is HarnessEvent.TurnTerminal }
        if (index < 0) return effects
        val terminal = (effects[index] as ClaudeCodeEffect.Emit).event as HarnessEvent.TurnTerminal
        val missing = delegatedCalls - (binding.state.delegatedToolCount() - startedBaseline)
        delegatedCalls = 0
        val notice = unreachedCallsNotice(terminal, missing) ?: return effects
        return effects.take(index) + ClaudeCodeEffect.Emit(HarnessEvent.Commit(terminal.runId, listOf(notice), written = false)) + effects.drop(index)
    }

    private suspend fun perform(produced: List<ClaudeCodeEffect>) {
        if (produced.isEmpty()) return
        val effects = withUnreachedCalls(produced)
        for (effect in effects) when (val event = (effect as? ClaudeCodeEffect.Emit)?.event) {
            is HarnessEvent.TurnTerminal -> requests.end(event.runId)
            is HarnessEvent.Lost -> requests.close()
            else -> Unit
        }
        if (!lane.enqueue(effects)) return overflow()
        for (effect in effects) when (effect) {
            ClaudeCodeEffect.Interrupt -> own.launch {
                try { connection.interrupt() } catch (e: CancellationException) { throw e } catch (e: Exception) { /* the stop deadline decides */ }
            }
            ClaudeCodeEffect.Kill -> own.launch(start = CoroutineStart.ATOMIC) { connection.close() }
            else -> Unit
        }
    }

    private fun overflow() {
        own.launch(start = CoroutineStart.ATOMIC) {
            gate.withLock { reducer.close() }
            requests.close()
            connection.close()
            lane.abort("The event buffer overflowed")
        }
    }

    private suspend fun lose(reason: String) = gate.withLock { perform(reducer.lost(reason)) }

    /** Drains what the transport already buffered, so a result that came before the end of output still wins, then reports the loss. */
    private suspend fun collect() {
        try {
            connection.messages.collect { message -> activity.beat(); gate.withLock { perform(reducer.receive(message)) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return lose("Handling Claude Code output failed: ${e.message}")
        }
        lose(connection.lost.await().detail)
    }
}
