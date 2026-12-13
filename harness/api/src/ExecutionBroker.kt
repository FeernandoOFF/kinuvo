package kinuvo.harness

import kinuvo.protocol.approval.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement
import kotlin.uuid.Uuid

/** Lives with the execution connection, never with an individual Device connection. */
class ExecutionBroker(private val state: ExecutionState) {
    private val lock = Mutex()
    private val pending = mutableMapOf<InteractionId, CompletableDeferred<JsonElement>>()
    private val validators = mutableMapOf<InteractionId, (JsonElement) -> Unit>()
    private val sourceIds = mutableSetOf<InteractionId>()
    private var closed = false

    suspend fun ask(request: PendingInteraction, validate: (JsonElement) -> Unit = {}): JsonElement {
        val id = InteractionId(Uuid.random().toString())
        val normalized = request.withId(id)
        val answer = lock.withLock {
            check(!closed) { "Execution connection was lost" }
            check(sourceIds.add(request.id)) { "Duplicate request ID" }
            CompletableDeferred<JsonElement>().also {
                pending[id] = it
                validators[id] = validate
                state.request(normalized)
            }
        }
        try { return answer.await() }
        finally { if (lock.withLock { pending.remove(id); validators.remove(id); sourceIds.remove(request.id); !closed }) state.resolve(id) }
    }

    /** Checks an answer before a caller claims a batch; leaves the request open. */
    suspend fun validate(id: InteractionId, value: JsonElement) = lock.withLock { validators[id]?.invoke(value) }

    suspend fun answer(id: InteractionId, value: JsonElement): Boolean = lock.withLock {
        val answer = pending[id] ?: return@withLock false
        validators[id]?.invoke(value)
        if (!state.resolve(id)) return@withLock false
        answer.complete(value)
    }

    /** Closes first, then reports the loss, then wakes the waiters, so a waiter never resolves what the loss already dropped. */
    suspend fun lost() {
        val waiting = lock.withLock {
            closed = true
            pending.values.toList().also { pending.clear(); validators.clear() }
        }
        try { state.lost() } finally { waiting.forEach { it.cancel() } }
    }
}
