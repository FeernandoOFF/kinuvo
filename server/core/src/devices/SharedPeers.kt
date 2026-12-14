package kinuvo.server.devices

import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.push.PushSubscription
import kinuvo.server.storage.KinuvoDatabase

/** An embedded Server's own client ([local]) plus the Devices that paired with it over the network ([network]). */
class SharedPeers(private val local: PeerRegistry, private val network: PeerRegistry) : PeerRegistry {
    private fun owner(token: String) = if (local.valid(token)) local else network
    override val pairable get() = network.pairable
    override suspend fun load(database: KinuvoDatabase) = network.load(database)
    override suspend fun authenticate(device: String, token: String?, pairingCode: String?) =
        authenticate(device, token, pairingCode, null)
    override suspend fun authenticate(device: String, token: String?, pairingCode: String?, tailcatPeer: String?) =
        if (token != null && local.valid(token)) local.authenticate(device, token, null) else network.authenticate(device, token, pairingCode, tailcatPeer)
    override fun valid(token: String) = local.valid(token) || network.valid(token)
    override fun management(token: String) = owner(token).management(token)
    override fun deviceOf(token: String) = owner(token).deviceOf(token)
    override val credentialChanges get() = network.credentialChanges
    override fun capabilities(token: String) = owner(token).capabilities(token)
    override suspend fun rotate(token: String) = owner(token).rotate(token)
    override fun toolDevices() = local.toolDevices() + network.toolDevices()
    override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = owner(token).setTools(token, tools)
    override fun pairing(refresh: Boolean, management: Boolean) = network.pairing(refresh, management)
    override fun paired(token: String) = network.paired(token)
    override suspend fun revoke(id: String) = network.revoke(id)
    override val tailcatActive get() = network.tailcatActive
    override fun tailcatInvite(code: String, payload: String, ttlSeconds: Int, bound: Set<String>) = network.tailcatInvite(code, payload, ttlSeconds, bound)
    override fun tailcatPhoneOf(code: String) = network.tailcatPhoneOf(code)
    override fun tailcatRevoke(phone: String) = network.tailcatRevoke(phone)
    override fun onTailcatChanged(listener: () -> Unit) = network.onTailcatChanged(listener)
    override val pushable get() = network.pushable
    override suspend fun setPush(token: String, subscription: PushSubscription?) = owner(token).setPush(token, subscription)
    override fun pushSubscriptions() = network.pushSubscriptions()
    override suspend fun dropPush(endpoint: String) = network.dropPush(endpoint)
}
