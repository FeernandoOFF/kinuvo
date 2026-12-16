package kinuvo.server

import kinuvo.protocol.runtime.GatewayLimits

data class ConnectionSecurity(
    val validationIntervalMillis: Long = 30_000,
    val invalidScreenAcksPerMinute: Int = 600,
    val gateway: GatewayLimits = GatewayLimits(),
    val screenAcksPerMinute: Int = 15_000,
)
