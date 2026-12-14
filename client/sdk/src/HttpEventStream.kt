package kinuvo.client

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlin.time.Duration

internal class StreamFailure(val end: StreamEnd) : Exception()
internal data class HttpStreamEvent(val name: String, val data: String, val id: String?)

/** Watch the socket reader, including comments and partial frames, independently of consumer progress. */
internal suspend fun readEventStream(body: ByteReadChannel, idle: Duration, capacity: Int, accept: suspend (HttpStreamEvent) -> Unit) = coroutineScope {
    val queue = Channel<HttpStreamEvent>(capacity)
    val reader = launch {
        try {
            val parser = EventParser { if (!queue.trySend(it).isSuccess) throw StreamFailure(StreamEnd.Overflow) }
            val bytes = ByteArray(8192)
            while (true) {
                val count = try { withTimeout(idle) { body.readAvailable(bytes) } }
                catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); throw StreamFailure(StreamEnd.Idle) }
                if (count < 0) break
                for (i in 0 until count) parser.byte(bytes[i])
            }
        } finally { queue.close() }
    }
    try { for (event in queue) accept(event) }
    finally { reader.cancel(); body.cancel(null) }
}

private class EventParser(private val emit: (HttpStreamEvent) -> Unit) {
    private val line = Buffer()
    private val data = StringBuilder()
    private var name = ""
    private var id: String? = null
    private var cr = false
    private var size = 0
    private var first = true

    fun byte(byte: Byte) {
        if (++size > MAX_FRAME_SIZE) throw StreamFailure(StreamEnd.Overflow)
        if (byte == 10.toByte() && cr) { cr = false; return }
        cr = byte == 13.toByte()
        if (byte != 10.toByte() && !cr) { line.writeByte(byte); return }
        var text = line.readByteArray().decodeToString()
        if (first) { text = text.removePrefix("\uFEFF"); first = false }
        if (text.isEmpty()) {
            if (data.isNotEmpty()) emit(HttpStreamEvent(name, data.toString().dropLast(1), id))
            data.clear(); name = ""; id = null; size = 0
            return
        }
        if (text.startsWith(':')) { size = data.length; return }
        val key = text.substringBefore(':')
        val value = text.substringAfter(':', "").removePrefix(" ")
        when (key) {
            "event" -> name = value
            "data" -> data.append(value).append('\n')
            "id" -> if ('\u0000' !in value) id = value
        }
    }
}
