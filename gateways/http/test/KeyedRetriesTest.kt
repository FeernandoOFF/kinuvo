package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.JsonPrimitive

private val credential = Credential("token")
private val other = Credential("other-token")
private val bodyA = KeyedRetries.fingerprint("a".encodeToByteArray())
private val bodyB = KeyedRetries.fingerprint("b".encodeToByteArray())

val KeyedRetriesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a replay with the same key and body returns the stored outcome without recomputing", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val retries = KeyedRetries(backgroundScope)
            var calls = 0
            suspend fun compute() = Outcome.Ok(JsonPrimitive(++calls))
            val first = retries.resolve(credential, "op", "k1", bodyA, ::compute)
            val second = retries.resolve(credential, "op", "k1", bodyA, ::compute)
            assertEquals(1, calls)
            assertEquals(first, second)
            assertEquals(Outcome.Ok(JsonPrimitive(1)), second)
        }
    }

    test("the same key with a different body is a conflict, and the first result is untouched", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val retries = KeyedRetries(backgroundScope)
            var calls = 0
            suspend fun compute() = Outcome.Ok(JsonPrimitive(++calls))
            val first = retries.resolve(credential, "op", "k1", bodyA, ::compute)
            val conflict = retries.resolve(credential, "op", "k1", bodyB, ::compute)
            assertEquals(1, calls)
            assertEquals(Outcome.Ok(JsonPrimitive(1)), first)
            val failed = assertIs<Outcome.Failed>(conflict)
            assertEquals(WireErrorCode.Conflict, failed.error.code)
            assertEquals(first, retries.resolve(credential, "op", "k1", bodyA, ::compute))
            assertEquals(1, calls)
        }
    }

    test("different credentials or operations with the same key don't collide", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val retries = KeyedRetries(backgroundScope)
            var calls = 0
            suspend fun compute() = Outcome.Ok(JsonPrimitive(++calls))
            assertEquals(Outcome.Ok(JsonPrimitive(1)), retries.resolve(credential, "op", "k1", bodyA, ::compute))
            assertEquals(Outcome.Ok(JsonPrimitive(2)), retries.resolve(other, "op", "k1", bodyA, ::compute))
            assertEquals(Outcome.Ok(JsonPrimitive(3)), retries.resolve(credential, "other.op", "k1", bodyA, ::compute))
            assertEquals(3, calls)
        }
    }

    test("two concurrent requests for the same key run the command exactly once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val retries = KeyedRetries(backgroundScope)
            var entered = 0
            val release = CompletableDeferred<Unit>()
            suspend fun compute(): Outcome<JsonPrimitive> { entered++; release.await(); return Outcome.Ok(JsonPrimitive(1)) }
            val first = backgroundScope.async { retries.resolve(credential, "op", "k1", bodyA, ::compute) }
            val second = backgroundScope.async { retries.resolve(credential, "op", "k1", bodyA, ::compute) }
            runCurrent()
            // Both requests arrived while the command was still running, so only the first entered it.
            assertEquals(1, entered)
            release.complete(Unit)
            runCurrent()
            assertEquals(Outcome.Ok(JsonPrimitive(1)), first.await())
            assertEquals(first.await(), second.await())
            assertEquals(1, entered)
        }
    }

    test("a command that fails with an internal error isn't cached, and a retry runs it again", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val retries = KeyedRetries(backgroundScope)
            var calls = 0
            suspend fun compute() = if (++calls == 1) Outcome.Failed(WireError(WireErrorCode.Internal, "boom")) else Outcome.Ok(JsonPrimitive(calls))
            val first = retries.resolve(credential, "op", "k1", bodyA, ::compute)
            assertEquals(WireErrorCode.Internal, assertIs<Outcome.Failed>(first).error.code)
            assertEquals(Outcome.Ok(JsonPrimitive(2)), retries.resolve(credential, "op", "k1", bodyA, ::compute))
            assertEquals(2, calls)
        }
    }

    test("a cancelled command releases its key, and a concurrent waiter gets a retryable failure instead of that cancellation", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val retries = KeyedRetries(backgroundScope)
            var entered = 0
            val hang = CompletableDeferred<Unit>()
            suspend fun compute(): Outcome<JsonPrimitive> { entered++; hang.await(); error("unreachable: cancelled first") }
            val first = backgroundScope.launch { retries.resolve(credential, "op", "k1", bodyA, ::compute) }
            val second = backgroundScope.async { retries.resolve(credential, "op", "k1", bodyA, ::compute) }
            runCurrent()
            assertEquals(1, entered)
            first.cancel()
            runCurrent()
            val waiterResult = assertIs<Outcome.Failed>(second.await())
            assertEquals(WireErrorCode.Internal, waiterResult.error.code)
            // The key was released, so a later call for it recomputes instead of replaying anything.
            suspend fun recompute() = Outcome.Ok(JsonPrimitive(2))
            assertEquals(Outcome.Ok(JsonPrimitive(2)), retries.resolve(credential, "op", "k1", bodyA, ::recompute))
        }
    }

    test("an entry expires after its retention and a later call recomputes", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val retries = KeyedRetries(backgroundScope, RetryLimits(retention = 30.seconds))
            var calls = 0
            suspend fun compute() = Outcome.Ok(JsonPrimitive(++calls))
            retries.resolve(credential, "op", "k1", bodyA, ::compute)
            runCurrent()
            assertEquals(1, calls)
            advanceTimeBy(31.seconds)
            runCurrent()
            assertEquals(Outcome.Ok(JsonPrimitive(2)), retries.resolve(credential, "op", "k1", bodyA, ::compute))
            assertEquals(2, calls)
        }
    }

    test("the oldest key is dropped once more than the capacity is held", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val retries = KeyedRetries(backgroundScope, RetryLimits(capacity = 2))
            var calls = 0
            suspend fun compute() = Outcome.Ok(JsonPrimitive(++calls))
            retries.resolve(credential, "op", "k1", bodyA, ::compute)
            retries.resolve(credential, "op", "k2", bodyA, ::compute)
            retries.resolve(credential, "op", "k3", bodyA, ::compute) // over capacity: evicts k1
            assertEquals(3, calls)
            // k2 and k3 are still held
            assertEquals(Outcome.Ok(JsonPrimitive(2)), retries.resolve(credential, "op", "k2", bodyA, ::compute))
            assertEquals(Outcome.Ok(JsonPrimitive(3)), retries.resolve(credential, "op", "k3", bodyA, ::compute))
            // k1 was evicted, so its key now recomputes instead of replaying the first call's stored outcome
            assertEquals(Outcome.Ok(JsonPrimitive(4)), retries.resolve(credential, "op", "k1", bodyA, ::compute))
        }
    }
}
