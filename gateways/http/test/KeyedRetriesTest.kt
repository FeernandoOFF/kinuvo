package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds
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
