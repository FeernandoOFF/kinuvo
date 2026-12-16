package kinuvo.server

import kinuvo.protocol.operation.Capability
import kinuvo.protocol.runtime.Credential
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.execution.RemoteLinks
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.merge

/** One host-owned resolution point for Device and Execution grant credentials. */
internal class GatewayCredentials(private val auth: PeerRegistry, private val links: RemoteLinks) {
    val changes get() = merge(auth.credentialChanges.onSubscription { emit(Unit) }, links.credentialChanges.onSubscription { emit(Unit) })

    fun revision(credential: Credential): Any? = links.grantOf(credential.value)?.let { listOf(it.identity, it.agentIds, it.expiresAt) }
        ?: capabilities(credential)

    fun capabilities(credential: Credential): Set<Capability>? = when {
        links.exposure(credential.value) != null -> setOf(Capability.Link)
        auth.valid(credential.value) -> auth.capabilities(credential.value)
        else -> null
    }
}
