package kinuvo.sources

import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.datetime.TimeZone

/** Mints the ids the server hands out for new domain objects (Sessions, Runs, and the like). */
fun interface IdSource {
    fun next(): String
}

/**
 * Every source of non-determinism the server depends on: time, randomness, ids and dispatch. Production code takes
 * this (or its individual fields) as a constructor parameter, wired from a composition root; only [system] may
 * reach the real clock, dispatchers, random generator or id source.
 */
data class Sources(
    val clock: Clock,
    val timeZone: () -> TimeZone,
    val ids: IdSource,
    val random: Random,
    val dispatchers: Dispatchers,
) {
    data class Dispatchers(val default: CoroutineDispatcher, val io: CoroutineDispatcher)

    companion object
}

/** Adapts an epoch-millisecond reading, such as a class's own `clock: () -> Long`, into a [Clock]. */
fun clockOf(epochMilliseconds: () -> Long): Clock = object : Clock {
    override fun now(): Instant = Instant.fromEpochMilliseconds(epochMilliseconds())
}
