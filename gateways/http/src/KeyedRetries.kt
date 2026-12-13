package kinuvo.gateways.http

import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonElement

/** How long a keyed command's stored outcome replays for, and how many distinct keys the gateway keeps at once (ADR 0053). */
data class RetryLimits(val retention: Duration = 24.hours, val capacity: Int = 10_000) {
    init { require(capacity > 0) }
}

private data class RetryKey(val operation: String, val credential: String, val key: String)

/** One idempotency key's slot: the fingerprint that reserved it, and its in-flight or settled outcome. */
private class Slot(val fingerprint: ByteArray, val outcome: CompletableDeferred<Outcome<JsonElement>> = CompletableDeferred())

/**
 * Stores a [kinuvo.protocol.operation.Retry.Keyed] command's result by the caller's idempotency key (ADR 0053). The first
 * arrival for a key reserves it and runs [compute]; a concurrent or later request for the same key awaits that same
 * [Slot.outcome] instead of running [compute] again, so the command executes exactly once. A request whose [fingerprint]
 * doesn't match the reservation's is a [WireErrorCode.Conflict], checked immediately without waiting on [compute].
 *
 * A result settles into the slot (and replays for [RetryLimits.retention]) only when [compute] returns a usable outcome: an
 * [Outcome.Ok], or an [Outcome.Failed] with a declared business code. [WireErrorCode.Internal] (an unexpected exception the
 * dispatcher caught) and a thrown exception (cancellation: the caller disconnected, or compute() never got to finish) are
 * both uncertain outcomes, so the reservation is released instead of cached, and the next request for that key runs
 * [compute] again. A concurrent waiter still gets an answer in that case — a retryable [WireErrorCode.Internal] — rather than
 * inheriting the first caller's own cancellation.
 *
 * Bounded in memory, not Room: an entry expires after [RetryLimits.retention], and past [RetryLimits.capacity] held keys the
 * oldest *settled* one is dropped to make room; an in-flight reservation is never evicted.
 */
internal class KeyedRetries(private val scope: CoroutineScope, private val limits: RetryLimits = RetryLimits()) {
    private val lock = Mutex()
    private val slots = LinkedHashMap<RetryKey, Slot>()

    suspend fun resolve(credential: Credential, operation: String, key: String, fingerprint: ByteArray, compute: suspend () -> Outcome<JsonElement>): Outcome<JsonElement> {
        val retryKey = RetryKey(operation, credential.value, key)
        val reservation = Slot(fingerprint)
        val slot = lock.withLock { slots.getOrPut(retryKey) { reservation } }
        if (slot !== reservation) {
            if (!slot.fingerprint.contentEquals(fingerprint)) return Outcome.Failed(WireError(WireErrorCode.Conflict, "$operation was already called with idempotency key '$key' and a different request"))
            return slot.outcome.await()
        }

        val outcome = try {
            compute()
        } catch (e: Throwable) {
            lock.withLock { if (slots[retryKey] === slot) slots.remove(retryKey) }
            // The real exception (often cancellation) is this caller's own; a concurrent waiter gets a retryable answer instead.
            slot.outcome.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "$operation was interrupted before it finished; retry it")))
            throw e
        }
        val cacheable = outcome !is Outcome.Failed || outcome.error.code != WireErrorCode.Internal
        lock.withLock {
            if (cacheable) evictSettled() else slots.remove(retryKey)
        }
        slot.outcome.complete(outcome)
        if (cacheable) scope.launch { delay(limits.retention); lock.withLock { if (slots[retryKey] === slot) slots.remove(retryKey) } }
        return outcome
    }

    /** Called while holding [lock]: drops the oldest settled slot until at or under capacity, never an in-flight one. */
    private fun evictSettled() {
        while (slots.size > limits.capacity) {
            val oldest = slots.entries.firstOrNull { it.value.outcome.isCompleted } ?: return
            slots.remove(oldest.key)
        }
    }

    companion object {
        fun fingerprint(body: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(body)
    }
}
