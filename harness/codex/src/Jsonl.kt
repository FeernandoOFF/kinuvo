package kinuvo.harness.codex

private const val NEWLINE = '\n'.code.toByte()

/** Splits a byte stream into newline-delimited lines however it is chunked; a line over [maxLineBytes] throws [CodexProtocolException]. */
class JsonlFramer(private val maxLineBytes: Int) {
    private var buffer = ByteArray(1024)
    private var size = 0
    private val ready = ArrayDeque<String>()

    fun feed(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset) {
        for (i in offset until offset + count) {
            val byte = bytes[i]
            if (byte == NEWLINE) {
                val end = if (size > 0 && buffer[size - 1] == '\r'.code.toByte()) size - 1 else size
                ready += buffer.decodeToString(0, end)
                size = 0
            } else {
                if (size >= maxLineBytes) throw CodexProtocolException("Line exceeds $maxLineBytes bytes")
                if (size == buffer.size) buffer = buffer.copyOf(minOf(buffer.size * 2, maxLineBytes))
                buffer[size++] = byte
            }
        }
    }

    /** The next complete line, or null; an unterminated tail waits for more bytes and is dropped at end of input. */
    fun poll(): String? = ready.removeFirstOrNull()
}
