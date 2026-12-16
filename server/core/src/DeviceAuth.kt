package kinuvo.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.server.devices.*
import kinuvo.server.plugin.TailcatInvite
import kinuvo.server.plugin.TailcatTunnel
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.device.*
import kinuvo.protocol.push.*
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.session.*
import kotlinx.serialization.Serializable
import kinuvo.server.plugin.sha256 as digest
import kinuvo.server.storage.DeviceRecord
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.storage.NewDevice
import kinuvo.server.storage.OwnershipSnapshot
import kinuvo.server.storage.OwnershipStore
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock as withMutex
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.time.Instant
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.days

/** A paired Device with its active token, as the earlier release's devices file stored it and [DeviceAuth.devices] reads it. */
@Serializable
data class PairedDevice(val name: String, val tokenSha256: String, val pairedAt: String, val tools: Set<DeviceToolKind> = emptySet(), val lastSeen: String? = null,
    val id: String, val management: Boolean, val expiresAt: String, val push: PushSubscription? = null, val tailcatPhone: String? = null) {
    val capabilities get() = grants(management)
}

internal fun grants(management: Boolean) = if (management) setOf(Capability.Device, Capability.Management) else setOf(Capability.Device)

private val log = KotlinLogging.logger {}
private const val MIN_INVITE_SECONDS = 10

/**
 * Pairing codes and the Tailcat window live here; Devices and their tokens are the Server database's ownership tables, loaded by [load] and read
 * from a snapshot that every command refreshes. Session tokens stay in memory.
 */
class DeviceAuth(private val now: () -> Instant) : PeerRegistry {
    private val lock = Lock()
    private val commands = Mutex()
    private var store: OwnershipStore? = null
    /** Runs between a command's commit and the snapshot refresh; tests cancel there. */
    internal var afterCommit: suspend () -> Unit = {}
    @Volatile private var snapshot = OwnershipSnapshot.Empty
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val credentialChanges = changes.asSharedFlow()
    private val sessionTokens = mutableSetOf<String>()
    /** The app's own connections to the Server it embeds, which share their Device tools like paired Devices. */
    private val sessionDevices = mutableMapOf<String, ToolDevice>()
    var onNewCode: ((String) -> Unit)? = null
    var port = 0
    var addresses: () -> List<String> = { emptyList() }
    private val tailcatLock = Lock()
    private var tunnel: TailcatTunnel? = null
    private var window: TailcatWindow? = null
    /** Unpairs a phone from the private tunnel when its Device is revoked while no tunnel is serving. */
    @Volatile var offlineTailcatRevoke: (String) -> Unit = {}
    override val tailcatActive get() = tailcatLock.withLock { tunnel != null }
    @Volatile private var tailcatListener: () -> Unit = {}
    override fun onTailcatChanged(listener: () -> Unit) { tailcatListener = listener }
    var publicUrl: String? = null
    var learnedUrl: () -> String? = { null }
    @Volatile override var pairable = true
    @Volatile var pairingCode = ""; private set
    private var codeExpires = Instant.DISTANT_PAST
    private var codeManagement = false
    private var attempts = 0

    /** Reads the Devices and tokens from [database]; Devices are unknown until then. */
    override suspend fun load(database: KinuvoDatabase) = commands.withMutex {
        store = database.ownership
        snapshot = database.ownership.snapshot()
    }

    override suspend fun authenticate(device: String, token: String?, pairingCode: String?) =
        authenticate(device, token, pairingCode, null)

    override suspend fun authenticate(device: String, token: String?, pairingCode: String?, tailcatPeer: String?): String? {
        if (token != null) {
            lock.withLock {
                if (token in sessionTokens) return token.also {
                    // A reconnect with a new session token replaces the app's earlier one rather than adding another Device.
                    sessionDevices.entries.removeAll { (other, own) -> other != it && own.name == device.take(80) }
                    sessionDevices[it] = (sessionDevices[it] ?: ToolDevice(identity(sha256(it)), "", emptySet())).copy(name = device.take(80))
                }
            }
            return token.takeIf { valid(it) }?.also { seen(it) }
        }
        val claim = lock.withLock {
            if (!pairable || pairingCode == null || this.pairingCode.isEmpty() || now() >= codeExpires) return null
            if (++attempts > 10) { closePairing(); return null }
            if (!constantTimeEquals(pairingCode.encodeToByteArray(), this.pairingCode.encodeToByteArray())) { if (attempts >= 10) closePairing(); return null }
            val phone = tailcatLock.withLock { tunnel?.phoneOf(this.pairingCode)?.takeIf { it == tailcatPeer } }
            Pairing(codeManagement, phone).also { closePairing() }
        }
        val newToken = randomToken()
        val hash = sha256(newToken)
        val time = now()
        command { it.pair(time.toEpochMilliseconds(), NewDevice(identity(hash), device.take(80), time.toEpochMilliseconds(), time.toEpochMilliseconds(), emptySet(),
            (time + 90.days).toEpochMilliseconds(), null, claim.tailcatPhone, tokenId(hash), hash, grants(claim.management))) }
        return newToken
    }

    private class Pairing(val management: Boolean, val tailcatPhone: String?)

    override fun valid(token: String): Boolean { lock.withLock {
        if (token in sessionTokens) return true
        return snapshot.resolve(sha256(token), now().toEpochMilliseconds()) != null
    } }

    override fun management(token: String) = Capability.Management in capabilities(token)

    override fun capabilities(token: String): Set<Capability> = lock.withLock {
        if (token in sessionTokens) grants(management = true) else snapshot.find(sha256(token))?.token?.capabilities.orEmpty()
    }

    fun currentPairingCode(): String { lock.withLock {
        if (!pairable) error("Pairing is disabled")
        if (pairingCode.isEmpty() || now() >= codeExpires) refreshCode(management = snapshot.devices.isEmpty())
        return pairingCode
    } }

    override fun pairing(refresh: Boolean, management: Boolean): PairingCode? {
        val (current, expires, bound) = lock.withLock {
            if (!pairable) return null
            if (refresh || pairingCode.isEmpty() || now() >= codeExpires || codeManagement != management) refreshCode(management)
            Triple(PairingCode(pairingCode, codeExpires.toString(), port, addresses(), publicUrl ?: learnedUrl(), codeManagement), codeExpires,
                snapshot.devices.mapNotNull { it.tailcatPhone }.toSet())
        }
        return current.copy(tailcatInvite = tailcatInvite(current.code, expires, bound))
    }

    /** Serves pairing through [tunnel] from now on, or stops when null; the caller closes the tunnel it passed earlier. */
    fun tailcat(tunnel: TailcatTunnel?) {
        tailcatLock.withLock {
            window?.invite?.let { runCatching { it.close() } }
            window = null
            this.tunnel = tunnel
        }
        tailcatListener()
    }

    override fun tailcatInvite(code: String, payload: String, ttlSeconds: Int, bound: Set<String>): TailcatInvite? {
        val phones = snapshot.devices.mapNotNull { it.tailcatPhone }.toSet() + bound
        return tailcatLock.withLock { tunnel?.invite(code, payload, ttlSeconds, phones) }
    }

    override fun tailcatPhoneOf(code: String): String? = tailcatLock.withLock { tunnel?.phoneOf(code) }

    override fun tailcatRevoke(phone: String) = tailcatLock.withLock {
        try { tunnel?.revoke(phone) ?: offlineTailcatRevoke(phone) }
        catch (e: Exception) { log.warn { "Could not revoke a Tailcat phone: ${e.message}" } }
    }

    internal fun tailcatPeer(port: Int): String? = tailcatLock.withLock { tunnel?.peerAt(port) }

    private class TailcatWindow(val code: String, val invite: TailcatInvite)

    private fun tailcatInvite(code: String, expires: Instant, bound: Set<String>): String? = tailcatLock.withLock {
        val tunnel = tunnel ?: return null
        window?.takeIf { it.code == code && it.invite.open }?.let { return it.invite.text }
        window?.invite?.let { runCatching { it.close() } }
        window = null
        val seconds = (expires - now()).inWholeSeconds.toInt()
        if (seconds < MIN_INVITE_SECONDS) return null
        val invite = try { tunnel.invite(code, ProtocolJson.encodeToString(TailcatPayload.serializer(), TailcatPayload(code)), seconds, bound) }
        catch (e: Exception) { log.warn { "Could not open a Tailcat pairing window: ${e.message}" }; return null }
        window = TailcatWindow(code, invite)
        invite.text
    }

    override fun paired(token: String): List<PairedDeviceInfo> {
        val current = snapshot.find(sha256(token))?.device?.id
        return devices().map { PairedDeviceInfo(it.id, it.name, it.pairedAt, it.lastSeen, current = it.id == current,
            tools = it.tools, management = it.management, expiresAt = it.expiresAt, push = it.push != null) }
    }

    override fun deviceOf(token: String): String? =
        snapshot.find(sha256(token))?.device?.id ?: lock.withLock { sessionDevices[token]?.id }

    override suspend fun revoke(id: String): Boolean {
        val device = command { store -> snapshot.device(id)?.also { store.revoke(id) } } ?: return false
        device.tailcatPhone?.let(::tailcatRevoke)
        return true
    }

    fun sessionToken(): String = lock.withLock { randomToken().also { sessionTokens += it } }

    fun refreshCode(management: Boolean = false): String { lock.withLock {
        check(pairable) { "Pairing is disabled" }
        pairingCode = randomToken()
        codeExpires = now() + 10.minutes
        codeManagement = management
        attempts = 0
        onNewCode?.invoke(pairingCode)
        return pairingCode
    } }

    private fun closePairing() { pairingCode = ""; codeExpires = Instant.DISTANT_PAST; attempts = 0 }

    fun cookieMaxAge(token: String): Int? = snapshot.resolve(sha256(token), now().toEpochMilliseconds())?.let {
        ((Instant.fromEpochMilliseconds(it.device.expiresAt) - now()).inWholeSeconds).toInt()
    }

    override suspend fun rotate(token: String): String {
        val replacement = randomToken()
        val hash = sha256(replacement)
        command { store ->
            check(valid(token)) { "Device access expired" }
            val device = requireNotNull(snapshot.find(sha256(token))?.device) { "This credential cannot be rotated" }
            val time = now()
            store.rotate(device.id, time.toEpochMilliseconds(), tokenId(hash), hash, (time + 90.days).toEpochMilliseconds())
        }
        return replacement
    }

    fun devices(): List<PairedDevice> = snapshot.let { snapshot -> snapshot.devices.map { it.paired(snapshot) } }

    override fun toolDevices(): List<ToolDevice> = lock.withLock { snapshot.devices.filter(::unexpired).map { ToolDevice(it.id, it.name, it.tools) } + sessionDevices.values.filter { it.tools.isNotEmpty() } }

    override suspend fun setTools(token: String, tools: Set<DeviceToolKind>): String {
        check(valid(token)) { "Device access expired" }
        lock.withLock { sessionDevices[token]?.let { own -> sessionDevices[token] = own.copy(tools = tools); return own.id } }
        val device = snapshot.find(sha256(token))?.device
        if (device == null) require(tools.isEmpty()) { "Pair this Device before enabling its tools" }
        else if (device.tools != tools) command { it.setTools(device.id, tools) }
        return device?.id ?: identity(sha256(token))
    }

    override val pushable = true

    override suspend fun setPush(token: String, subscription: PushSubscription?) {
        check(valid(token)) { "Device access expired" }
        val device = snapshot.find(sha256(token))?.device ?: return
        subscription?.let { require(it.endpoint.startsWith("https://")) { "Push endpoints must use HTTPS" } }
        command { it.setPush(device.id, subscription) }
    }

    override fun pushSubscriptions() = snapshot.devices.filter(::unexpired).mapNotNull { it.push }

    override suspend fun dropPush(endpoint: String) {
        if (snapshot.devices.any { it.push?.endpoint == endpoint }) command { it.dropPush(endpoint) }
    }

    /**
     * Runs one named store command, then refreshes the snapshot every read serves from; commands run one at a time. A committed command
     * is never left unpublished by cancellation, and a failed refresh clears the snapshot so no credential is accepted on stale data.
     */
    private suspend fun <R> command(block: suspend (OwnershipStore) -> R): R = commands.withMutex {
        val store = checkNotNull(store) { "Devices are not loaded" }
        withContext(NonCancellable) {
            val result = block(store)
            try {
                afterCommit()
                snapshot = store.snapshot()
            } catch (e: Throwable) {
                snapshot = OwnershipSnapshot.Empty
                throw e
            } finally {
                changes.tryEmit(Unit)
            }
            result
        }
    }

    private fun unexpired(device: DeviceRecord) = now().toEpochMilliseconds() < device.expiresAt
    private suspend fun seen(token: String) {
        val device = snapshot.find(sha256(token))?.device ?: return
        val time = now()
        if (device.lastSeen?.let { time - Instant.fromEpochMilliseconds(it) < 1.minutes } != true) command { it.touch(device.id, time.toEpochMilliseconds()) }
    }
    private fun DeviceRecord.paired(snapshot: OwnershipSnapshot) = PairedDevice(name, snapshot.active(id)?.tokenSha256.orEmpty(), Instant.fromEpochMilliseconds(pairedAt).toString(), tools,
        lastSeen?.let { Instant.fromEpochMilliseconds(it).toString() }, id, Capability.Management in snapshot.active(id)?.capabilities.orEmpty(),
        Instant.fromEpochMilliseconds(expiresAt).toString(), push, tailcatPhone)
    private fun identity(hash: String) = sha256("device:$hash").take(24)
    private fun randomToken() = secureRandomBytes(32).hex()
    private fun sha256(s: String) = digest(s.encodeToByteArray()).hex()
    private fun ByteArray.hex() = joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

internal fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
    if (a.size != b.size) return false
    var diff = 0
    for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
    return diff == 0
}
