package kinuvo.protocol.runtime

import kinuvo.protocol.MAX_CONCURRENT_REQUESTS
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Per-Server budgets include active and detached streams, and reserve POST slots for cancellation and Device answers. */
data class GatewayLimits(
    val activeStreams: Int = 64,
    val activeStreamsPerCredential: Int = 8,
    val retainedStreams: Int = 256,
    val retainedStreamsPerCredential: Int = 32,
    val concurrentPosts: Int = MAX_CONCURRENT_REQUESTS,
    val reservedPosts: Int = 8,
    val bodyBytes: Long = 15L * 1024 * 1024,
    val bootstrapBytes: Long = 4096,
    /** Bounds an unauthenticated bootstrap body, so a stalled upload can't hold the anonymous POST budget. */
    val bootstrapReadTimeout: Duration = 10.seconds,
) {
    init {
        require(activeStreams > 0 && activeStreamsPerCredential > 0 && retainedStreams >= activeStreams && retainedStreamsPerCredential >= activeStreamsPerCredential)
        require(concurrentPosts > 0 && reservedPosts > 0 && bodyBytes > 0 && bootstrapBytes > 0 && bootstrapReadTimeout.isPositive())
    }
}
