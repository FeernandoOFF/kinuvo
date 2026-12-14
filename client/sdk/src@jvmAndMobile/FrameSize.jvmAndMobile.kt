package kinuvo.client

import kinuvo.protocol.runtime.StreamEvents

internal actual val MAX_FRAME_SIZE: Long = StreamEvents.MaxFrameBytes.toLong()
