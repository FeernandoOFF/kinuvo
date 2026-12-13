package kinuvo.gateways.http

import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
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
private class RetryEntry(val fingerprint: ByteArray, val outcome: Outcome<JsonElement>)

/**
 * Stores a [kinuvo.protocol.operation.Retry.Keyed] command's result by the caller's idempotency key: a replay with the same
 * [fingerprint] returns the stored [Outcome], a different one is a [WireErrorCode.Conflict]. Bounded in memory: an entry expires
 * after [RetryLimits.retention], and the oldest is dropped once more than [RetryLimits.capacity] keys are held.
 */
internal class KeyedRetries(private val scope: CoroutineScope, private val limits: RetryLimits = RetryLimits()) {
    private val lock = Mutex()
    private val entries = LinkedHashMap<RetryKey, RetryEntry>()

    suspend fun resolve(credential: Credential, operation: String, key: String, fingerprint: ByteArray, compute: suspend () -> Outcome<JsonElement>): Outcome<JsonElement> {
        val retryKey = RetryKey(operation, credential.value, key)
        lock.withLock { entries[retryKey] }?.let { stored ->
            return if (stored.fingerprint.contentEquals(fingerprint)) stored.outcome
            else Outcome.Failed(WireError(WireErrorCode.Conflict, "$operation was already called with idempotency key '$key' and a different request"))
        }
        val outcome = compute()
        lock.withLock {
            entries[retryKey] = RetryEntry(fingerprint, outcome)
            while (entries.size > limits.capacity) entries.remove(entries.keys.first())
        }
        scope.launch { delay(limits.retention); lock.withLock { entries.remove(retryKey) } }
        return outcome
    }

    companion object {
        fun fingerprint(body: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(body)
    }
}
