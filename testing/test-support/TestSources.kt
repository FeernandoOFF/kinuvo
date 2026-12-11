@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.testing

import kinuvo.sources.IdSource
import kinuvo.sources.Sources
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

private class SequentialIds(private val prefix: String) : IdSource {
    private var counter = 0
    override fun next() = "$prefix-${++counter}"
}

/**
 * A deterministic [Sources] for this [TestScope]: a clock that reads [epoch] plus the scope's virtual elapsed
 * time, a seeded random generator, sequential ids, and both dispatchers pointed at the scope's own test scheduler
 * so everything in a test runs on one virtual timeline.
 */
fun TestScope.testSources(
    epoch: Instant = Instant.fromEpochMilliseconds(0),
    timeZone: TimeZone = TimeZone.UTC,
    randomSeed: Int = 0,
    idPrefix: String = "test",
): Sources {
    val dispatcher = StandardTestDispatcher(testScheduler)
    val clock = object : Clock {
        override fun now(): Instant = epoch + testScheduler.currentTime.milliseconds
    }
    return Sources(
        clock = clock,
        timeZone = { timeZone },
        ids = SequentialIds(idPrefix),
        random = Random(randomSeed),
        dispatchers = Sources.Dispatchers(default = dispatcher, io = dispatcher),
    )
}

/** The instant [testClock] and [fixedSources] read: a fixed point, so a test that needs only "some time" stays deterministic. */
const val TEST_EPOCH_MILLIS = 1_790_000_000_000L

val testClock: () -> Long = { TEST_EPOCH_MILLIS }

val testNowSeconds: () -> Long = { TEST_EPOCH_MILLIS / 1000 }

val testNow: () -> Instant = { Instant.fromEpochMilliseconds(TEST_EPOCH_MILLIS) }

val testToday: () -> LocalDate = { testNow().toLocalDateTime(TimeZone.UTC).date }

/**
 * A deterministic [Sources] for tests that have no [TestScope] to hang virtual time on: a clock frozen at [epoch],
 * a seeded random generator, sequential ids and an unconfined test dispatcher for both dispatchers.
 */
fun fixedSources(
    epoch: Instant = Instant.fromEpochMilliseconds(TEST_EPOCH_MILLIS),
    timeZone: TimeZone = TimeZone.UTC,
    randomSeed: Int = 0,
    idPrefix: String = "test",
): Sources {
    val dispatcher = UnconfinedTestDispatcher()
    return Sources(
        clock = object : Clock { override fun now(): Instant = epoch },
        timeZone = { timeZone },
        ids = SequentialIds(idPrefix),
        random = Random(randomSeed),
        dispatchers = Sources.Dispatchers(default = dispatcher, io = dispatcher),
    )
}
