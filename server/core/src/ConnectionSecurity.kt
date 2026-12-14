package kinuvo.server

import kinuvo.protocol.MAX_CONCURRENT_REQUESTS
import kinuvo.protocol.runtime.GatewayLimits

data class ConnectionSecurity(
    val authenticationTimeoutMillis: Long = 10_000,
    val validationIntervalMillis: Long = 30_000,
    val concurrentRequests: Int = MAX_CONCURRENT_REQUESTS,
    val messagesPerMinute: Int = 600,
    val gateway: GatewayLimits = GatewayLimits(concurrentPosts = concurrentRequests),
    val screenAcksPerMinute: Int = 15_000,
)
