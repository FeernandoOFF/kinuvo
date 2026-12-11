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
import kotlinx.coroutines.test.TestScope
import kotlinx.datetime.TimeZone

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
        timeZone = timeZone,
        ids = SequentialIds(idPrefix),
        random = Random(randomSeed),
        dispatchers = Sources.Dispatchers(default = dispatcher, io = dispatcher),
    )
}
