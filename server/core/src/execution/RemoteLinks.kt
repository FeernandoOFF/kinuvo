package kinuvo.server.execution

import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kinuvo.protocol.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.server.constantTimeEquals
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid
import kotlin.concurrent.Volatile
import kinuvo.server.plugin.sha256 as digest
import kinuvo.server.storage.ExecutionGrantRecord
import kinuvo.server.storage.ExecutionGrantStore
import kinuvo.server.storage.KinuvoDatabase
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock as withMutex

/** Private Server storage. Never serialize this value into a public catalog or event. */
@Serializable
data class RemoteSecrets(val links: List<SaveRemoteLink> = emptyList(), val tunnels: List<RemoteTunnel> = emptyList())

/** The secret that reopens the private tunnel to the Server linked as [id]; its address in [SaveRemoteLink.url] is only an opaque key. */
@Serializable
data class RemoteTunnel(val id: String, val link: String)

const val TUNNEL_PREFIX = "tailcat:"

class RemoteLinks(private val now: () -> Long, initial: RemoteSecrets = RemoteSecrets(), private val persist: (RemoteSecrets) -> Unit = {}) {
    private val lock = Lock()
    private var secrets = initial
    private val commands = Mutex()
    private var store: ExecutionGrantStore? = null
    @Volatile private var grants: List<ExecutionGrantRecord> = emptyList()
    private val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val credentialChanges: SharedFlow<Unit> get() = changes

    fun link(id: String): SaveRemoteLink = lock.withLock { requireNotNull(secrets.links.firstOrNull { it.id == id }) { "Remote Server connection is not configured" } }
    fun save(link: SaveRemoteLink) = lock.withLock {
        require(link.id.isNotBlank() && link.token.isNotBlank())
        requireSecureTransport(link.url, allowCleartext = true)
        val next = secrets.copy(links = secrets.links.filterNot { it.id == link.id } + link, tunnels = secrets.tunnels.filterNot { it.id == link.id })
        persist(next)
        secrets = next
    }
    /** Links the Server reached through the tunnel secret [tunnel] by its exposure [token]; the key stays private to this Server. */
    fun saveTunnel(id: String, tunnel: String, token: String): SaveRemoteLink = lock.withLock {
        require(id.isNotBlank() && token.isNotBlank() && tunnel.isNotBlank())
        val link = SaveRemoteLink(id, "$TUNNEL_PREFIX${Uuid.random()}", token)
        val next = secrets.copy(links = secrets.links.filterNot { it.id == id } + link, tunnels = secrets.tunnels.filterNot { it.id == id } + RemoteTunnel(id, tunnel))
        persist(next)
        secrets = next
        link
    }
    fun tunnel(id: String): String? = lock.withLock { secrets.tunnels.firstOrNull { it.id == id }?.link }
    suspend fun load(database: KinuvoDatabase) = commands.withMutex {
        store = database.executionGrants
        grants = database.executionGrants.all()
    }

    private suspend fun <T> command(block: suspend (ExecutionGrantStore) -> T): T = commands.withMutex {
        val storage = checkNotNull(store) { "Execution grants have not been loaded" }
        withContext(NonCancellable) {
            val result = runCatching { block(storage) }
            val refreshed = runCatching { storage.all() }
            grants = refreshed.getOrElse { if (result.isSuccess) emptyList() else grants }
            changes.tryEmit(Unit)
            result.getOrThrow().also { refreshed.getOrThrow() }
        }
    }

    suspend fun grant(grant: ExposureGrant): String {
        require(grant.id.isNotBlank() && grant.agentIds.isNotEmpty())
        val expiry = grant.expiresAt ?: (now() + DEFAULT_LIFETIME_MILLIS)
        require(expiry > now()) { "Grant expiry must be in the future" }
        val token = newToken()
        command { it.grant(ExecutionGrantRecord(Uuid.random().toString(), grant.id, sha256(token), grant.agentIds, expiry)) }
        return token
    }

    suspend fun rotate(id: String, expiresAt: Long = requireNotNull(grant(id)).expiresAt): String {
        val token = newToken()
        rotate(id, token, expiresAt)
        return token
    }

    internal suspend fun rotate(id: String, token: String, expiresAt: Long = requireNotNull(grant(id)).expiresAt) {
        require(expiresAt > now()) { "Grant expiry must be in the future" }
        command { it.rotate(id, sha256(token), expiresAt) }
    }

    fun grant(id: String): ExecutionGrantRecord? = grants.firstOrNull { it.id == id }
    fun grantOf(token: String): ExecutionGrantRecord? {
        val hash = digest(token.encodeToByteArray())
        return grants.firstOrNull { constantTimeEquals(it.tokenSha256.hexToByteArray(), hash) && it.expiresAt > now() }
    }
    suspend fun bind(token: String, phone: String) = command { it.bind(sha256(token), phone, now()) }
    fun phones(): Set<String> = grants.mapNotNull { it.phone }.toSet()
    fun grants(): List<ExposureGrant> = grants.map { ExposureGrant(it.id, it.agentIds, it.expiresAt) }
    suspend fun revoke(id: String) = command { it.revoke(id) }
    suspend fun claim(token: String, agentId: AgentId, sessionId: SessionId) =
        checkNotNull(store).claim(sha256(token), agentId, sessionId, now())
    suspend fun owns(token: String, agentId: AgentId, sessionId: SessionId) =
        checkNotNull(store).owns(sha256(token), agentId, sessionId, now())
    fun exposure(token: String): Set<AgentId>? = grantOf(token)?.agentIds

    private fun sha256(token: String) = digest(token.encodeToByteArray()).toHexString()
    internal fun newToken() = Uuid.random().toString() + Uuid.random().toString()
    private companion object { const val DEFAULT_LIFETIME_MILLIS = 90 * 24 * 60 * 60 * 1000L }
}
