package kinuvo.harness

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update

/** How long a running turn may show nothing before it counts as stalled; long reasoning stays well under it. */
const val STALL_MILLIS = 15 * 60_000L

/** The Notice a stalled turn ends with. */
const val HARNESS_STALLED = "harness_stalled"

/** Detects a turn whose harness went quiet. [beat] marks any sign of progress. */
class StallWatch(private val limitMillis: Long = STALL_MILLIS) {
    private val beats = MutableStateFlow(0L)

    val limit get() = if (limitMillis >= 60_000) "${limitMillis / 60_000} minutes" else "${limitMillis / 1000} seconds"

    fun beat() = beats.update { it + 1 }

    /** Calls [stalled] once per quiet spell of [limitMillis], unless [excused]: no turn runs, or it waits on a tool or the owner. */
    suspend fun watch(excused: suspend () -> Boolean, stalled: suspend () -> Unit) {
        beats.collectLatest {
            do delay(limitMillis) while (excused())
            stalled()
        }
    }
}
