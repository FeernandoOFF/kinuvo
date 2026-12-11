package kinuvo.harness

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * A ported adapter's way to a runner: [send] queues without suspending, so it is safe under any lock, and one consumer owned by the
 * binding's scope delivers in order. A lane failure drops its event; closing the lane or cancelling the scope stops the consumer.
 */
class EventLane(private val events: HarnessSink) {
    private val outbox = Channel<HarnessEvent>(Channel.UNLIMITED)
    @Volatile private var consumer: Job? = null

    /** Starts atomically, so cancelling [scope] before the consumer first runs still ends in its cleanup. */
    fun start(scope: CoroutineScope) { consumer = scope.launch(start = CoroutineStart.ATOMIC) { consume() } }

    /** False once the lane is closed or its consumer is gone. */
    fun send(event: HarnessEvent): Boolean = outbox.trySend(event).isSuccess

    /** Stops the consumer and drops what is buffered. */
    fun close() {
        outbox.cancel()
        consumer?.cancel()
    }

    private suspend fun consume() {
        try {
            for (event in outbox) {
                currentCoroutineContext().ensureActive()
                try { events.emit(event) }
                catch (e: CancellationException) { currentCoroutineContext().ensureActive() }
                catch (e: Exception) { /* the lane drops it */ }
            }
        } finally { outbox.cancel() }
    }
}
