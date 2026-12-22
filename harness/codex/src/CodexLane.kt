package kinuvo.harness.codex

import kinuvo.harness.HarnessEvent
import kinuvo.harness.SessionBinding
import kinuvo.protocol.session.AgentEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/**
 * What a Codex session owes its runner: the reducer queues effects here without waiting, and one consumer owned by the binding's scope
 * applies them in order, outside every lock. A failed effect stops the rest except the loss; [onFailure] is told so the session loses the generation.
 */
internal class CodexLane(
    private val binding: SessionBinding,
    private val onFailure: (Exception) -> Unit,
    capacity: Int = 4096,
) {
    private val outbox = Channel<CodexEffect>(capacity)
    private val sink = binding.state.boundSink()
    private lateinit var scope: CoroutineScope
    @Volatile private var consumer: Job? = null
    @Volatile private var aborted = false
    private var failed = false
    private var finished = false

    /** Starts atomically, so cancelling [scope] before the consumer first runs still ends in its cleanup. */
    fun start(scope: CoroutineScope) {
        this.scope = scope
        consumer = scope.launch(start = CoroutineStart.ATOMIC) { consume() }
    }

    /** Queues the effects that reach the runner or state; false when the buffer is full, and the caller loses the generation. */
    fun enqueue(effects: List<CodexEffect>): Boolean {
        if (aborted) return true
        for (effect in effects) {
            if (effect is CodexEffect.Interrupt || effect is CodexEffect.Kill) continue
            if (!outbox.trySend(effect).isSuccess) return false
        }
        return true
    }

    /** Drops what is buffered and reports the loss itself, for a lane that cannot carry its own. */
    fun abort(reason: String) {
        if (aborted) return
        aborted = true
        outbox.cancel()
        consumer?.cancel()
        scope.launch(start = CoroutineStart.ATOMIC) { withContext(NonCancellable) { lose(HarnessEvent.Lost(reason)) } }
    }

    /** Stops the consumer and drops what is buffered. */
    fun close() {
        aborted = true
        outbox.cancel()
        consumer?.cancel()
    }

    private suspend fun consume() {
        for (effect in outbox) {
            try {
                apply(effect)
            } catch (e: CancellationException) {
                currentCoroutineContext().ensureActive()
            } catch (e: Exception) {
                if (!failed) {
                    failed = true
                    onFailure(e)
                }
            }
        }
    }

    private suspend fun apply(effect: CodexEffect) {
        if (finished) return
        val lost = (effect as? CodexEffect.Emit)?.event as? HarnessEvent.Lost
        if (failed && lost == null) return
        when (effect) {
            is CodexEffect.Emit -> when (val event = effect.event) {
                is HarnessEvent.Lost -> lose(event)
                is HarnessEvent.Output -> {
                    sink.publish(event.event)
                    binding.events.emit(event)
                }
                is HarnessEvent.Commit -> {
                    binding.events.emit(event)
                    binding.state.committed(event.entries)
                }
                else -> binding.events.emit(event)
            }
            is CodexEffect.Phase -> sink.publish(AgentEvent.ExecutionPhaseChanged(effect.phase))
            is CodexEffect.Interrupt, CodexEffect.Kill -> Unit
        }
    }

    private suspend fun lose(event: HarnessEvent.Lost) {
        finished = true
        try { binding.broker.lost() } finally { binding.events.emit(event) }
    }
}
