package kinuvo.sources

import kotlin.random.Random
import kotlin.time.Clock
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.TimeZone

/** The real clock, time zone, dispatchers, random generator and id source. Call once, at a composition root. */
fun Sources.Companion.system() = Sources(
    clock = Clock.System,
    timeZone = { TimeZone.currentSystemDefault() },
    ids = IdSource { Uuid.random().toString() },
    random = Random,
    dispatchers = Sources.Dispatchers(default = Dispatchers.Default, io = systemIo()),
)

internal expect fun systemIo(): CoroutineDispatcher
