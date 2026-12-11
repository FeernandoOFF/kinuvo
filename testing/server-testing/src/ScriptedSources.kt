package kinuvo.testing.server

import kinuvo.sources.IdSource
import kinuvo.sources.Sources
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.datetime.TimeZone

private class InlineDispatcher : CoroutineDispatcher() {
    override fun dispatch(context: CoroutineContext, block: Runnable) = block.run()
}

/** A [Sources] with a frozen clock, a seeded random generator, sequential ids and inline dispatch, for fixtures that need no virtual time of their own. */
fun frozenSources(epochMilliseconds: Long = 1_790_000_000_000L): Sources {
    var counter = 0
    val inline = InlineDispatcher()
    return Sources(
        clock = object : Clock { override fun now() = Instant.fromEpochMilliseconds(epochMilliseconds) },
        timeZone = { TimeZone.UTC },
        ids = IdSource { "frozen-${++counter}" },
        random = Random(0),
        dispatchers = Sources.Dispatchers(default = inline, io = inline),
    )
}
