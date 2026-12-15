package kinuvo.protocol.connection

import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.EventDescriptor
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.usage.Usage
import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

/** HTTP catalog versions are independent of the WebSocket protocol. */
object CatalogVersion {
    const val Current = 2
    const val Header = "Kinuvo-Catalog"
}

/** Pair once with [pairingCode], or reconnect with a bearer credential. */
@Serializable
data class BootstrapParams(val device: String, val pairingCode: String? = null, val timeZone: String? = null,
    @Required val catalogMajor: Int = CatalogVersion.Current)

@Serializable
data class BootstrapResult(val token: String, val connection: ConnectionDescription)

/** Discovery includes served operations; [granted] determines which the caller may invoke. */
@Serializable
data class ConnectionDescription(
    @Required val catalogMajor: Int = CatalogVersion.Current,
    val operations: List<OperationDescriptor>,
    val events: List<EventDescriptor>,
    val granted: Set<Capability>,
    val serverName: String,
    val capabilities: ServerCapabilities,
    val deviceId: String? = null,
    val usage: Usage? = null,
) {
    val serverId get() = capabilities.serverId
    val management get() = Capability.Management in granted
}
