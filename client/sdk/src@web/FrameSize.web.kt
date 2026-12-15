package kinuvo.client

/** Web fetch supplies its own buffering; native event limits do not apply. */
internal actual val MAX_FRAME_SIZE: Long = Int.MAX_VALUE.toLong()
