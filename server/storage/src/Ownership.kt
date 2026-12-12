package kinuvo.server.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.push.PushSubscription

/** What a user may do; only the [Owner] exists in use today. */
enum class Role { Owner, Member }

class UserRecord(val id: String, val name: String, val role: Role, val createdAt: Long)

class DeviceRecord(
    val id: String,
    val userId: String,
    val name: String,
    val pairedAt: Long,
    val lastSeen: Long?,
    val tools: Set<DeviceToolKind>,
    val expiresAt: Long,
    val push: PushSubscription?,
    val tailcatPhone: String?,
)

/** A credential's record: only the SHA-256 of the token is stored, never the token. */
class TokenRecord(
    val id: String,
    val tokenSha256: String,
    val deviceId: String,
    val capabilities: Set<Capability>,
    val createdAt: Long,
    val expiresAt: Long,
    val revokedAt: Long?,
)

/** A Device with the token that resolved to it. */
class DeviceAccess(val device: DeviceRecord, val token: TokenRecord)

/** Everything the ownership tables hold, read at one point; resolution is a pure lookup over it. */
class OwnershipSnapshot internal constructor(val users: List<UserRecord>, val devices: List<DeviceRecord>, val tokens: List<TokenRecord>) {
    /** The Device whose token has [tokenSha256] unless that token was revoked, expired or not; null when it is unknown or revoked. */
    fun find(tokenSha256: String): DeviceAccess? {
        val token = tokens.firstOrNull { it.tokenSha256 == tokenSha256 && it.revokedAt == null } ?: return null
        return device(token.deviceId)?.let { DeviceAccess(it, token) }
    }

    /** The Device whose active token has [tokenSha256] at [now] (epoch milliseconds); null when it is unknown, revoked or expired. */
    fun resolve(tokenSha256: String, now: Long): DeviceAccess? = find(tokenSha256)?.takeIf { now < it.token.expiresAt }

    /** The Device's active token, even once expired; null when revoked or unknown. */
    fun active(deviceId: String): TokenRecord? = tokens.lastOrNull { it.deviceId == deviceId && it.revokedAt == null }

    fun device(id: String): DeviceRecord? = devices.firstOrNull { it.id == id }

    companion object {
        val Empty = OwnershipSnapshot(emptyList(), emptyList(), emptyList())
    }
}

@Entity(tableName = "users")
internal data class UserRow(
    @PrimaryKey val id: String,
    val name: String,
    val role: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
)

@Entity(
    tableName = "devices",
    foreignKeys = [ForeignKey(UserRow::class, ["id"], ["user_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("user_id")],
)
internal data class DeviceRow(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "user_id") val userId: String,
    val name: String,
    @ColumnInfo(name = "paired_at") val pairedAt: Long,
    @ColumnInfo(name = "last_seen") val lastSeen: Long?,
    val tools: String,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
    val push: String?,
    @ColumnInfo(name = "tailcat_phone") val tailcatPhone: String?,
)

@Entity(
    tableName = "tokens",
    foreignKeys = [ForeignKey(DeviceRow::class, ["id"], ["device_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("device_id"), Index("token_sha256", unique = true)],
)
internal data class TokenRow(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "token_sha256") val tokenSha256: String,
    @ColumnInfo(name = "device_id") val deviceId: String,
    val capabilities: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
    @ColumnInfo(name = "revoked_at") val revokedAt: Long?,
)

@Dao
internal interface UserDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun put(row: UserRow)

    @Query("SELECT * FROM users ORDER BY created_at, rowid")
    suspend fun all(): List<UserRow>

    @Query("SELECT * FROM users WHERE role = :role ORDER BY created_at, rowid LIMIT 1")
    suspend fun firstWithRole(role: String): UserRow?
}

@Dao
internal interface DeviceDao {
    @Insert
    suspend fun put(row: DeviceRow)

    @Query("SELECT * FROM devices ORDER BY paired_at, rowid")
    suspend fun all(): List<DeviceRow>

    @Query("SELECT * FROM devices WHERE id = :id")
    suspend fun get(id: String): DeviceRow?

    @Query("DELETE FROM devices WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE devices SET last_seen = :at WHERE id = :id")
    suspend fun seen(id: String, at: Long)

    @Query("UPDATE devices SET tools = :tools WHERE id = :id")
    suspend fun setTools(id: String, tools: String)

    @Query("UPDATE devices SET expires_at = :expiresAt WHERE id = :id")
    suspend fun setExpiry(id: String, expiresAt: Long)

    @Query("UPDATE devices SET push = :push WHERE id = :id")
    suspend fun setPush(id: String, push: String?)
}

@Dao
internal interface TokenDao {
    @Insert
    suspend fun put(row: TokenRow)

    @Query("SELECT * FROM tokens ORDER BY created_at, rowid")
    suspend fun all(): List<TokenRow>

    @Query("UPDATE tokens SET revoked_at = :at WHERE device_id = :deviceId AND revoked_at IS NULL")
    suspend fun revoke(deviceId: String, at: Long)

    @Query("DELETE FROM tokens WHERE device_id = :deviceId AND revoked_at IS NOT NULL")
    suspend fun deleteRevoked(deviceId: String)

    @Query("SELECT * FROM tokens WHERE device_id = :deviceId AND revoked_at IS NULL ORDER BY created_at DESC, rowid DESC LIMIT 1")
    suspend fun active(deviceId: String): TokenRow?
}

/** A Device to write with the token that first opens it, as pairing or an import supplies them. */
class NewDevice(
    val id: String,
    val name: String,
    val pairedAt: Long,
    val lastSeen: Long?,
    val tools: Set<DeviceToolKind>,
    val expiresAt: Long,
    val push: PushSubscription?,
    val tailcatPhone: String?,
    val tokenId: String,
    val tokenSha256: String,
    val capabilities: Set<Capability>,
)

/**
 * The authoritative users, Devices and token records. Every change is a named command in one short transaction, and every Device
 * belongs to the single [Role.Owner] user, which the first command to need it creates.
 */
class OwnershipStore internal constructor(private val room: KinuvoRoomDatabase) {
    private val users = room.users()
    private val devices = room.devices()
    private val tokens = room.tokens()
    private val receipts = room.importReceipt()
    private suspend fun <R> write(block: suspend () -> R): R = room.useWriterConnection { it.immediateTransaction { block() } }

    suspend fun snapshot(): OwnershipSnapshot = OwnershipSnapshot(users.all().map { it.record() }, devices.all().map { it.record() }, tokens.all().map { it.record() })

    /** The Owner user, created at [at] when there is none yet. */
    suspend fun owner(at: Long): UserRecord = write { ensureOwner(at) }

    /** Pairs a Device under the Owner, with its first token. */
    suspend fun pair(at: Long, device: NewDevice): Unit = write { put(ensureOwner(at).id, device) }

    /** Replaces the Device's active token: the old one is revoked at [at], and only it is kept as a revoked record. */
    suspend fun rotate(deviceId: String, at: Long, tokenId: String, tokenSha256: String, expiresAt: Long): Unit = write {
        val active = checkNotNull(tokens.active(deviceId)) { "Device $deviceId has no active token" }
        tokens.deleteRevoked(deviceId)
        tokens.revoke(deviceId, at)
        tokens.put(TokenRow(tokenId, tokenSha256, deviceId, active.capabilities, at, expiresAt, null))
        devices.setExpiry(deviceId, expiresAt)
    }

    /** Unpairs the Device; false when there is none. Its tokens go with it. */
    suspend fun revoke(deviceId: String): Boolean = write {
        val known = devices.get(deviceId) != null
        if (known) devices.delete(deviceId)
        known
    }

    suspend fun touch(deviceId: String, at: Long) = write { devices.seen(deviceId, at) }

    suspend fun setTools(deviceId: String, tools: Set<DeviceToolKind>) = write { devices.setTools(deviceId, tools.encode()) }

    /** Sets or clears the Device's push subscription; one Device holds an endpoint, so another that held it loses it. */
    suspend fun setPush(deviceId: String, push: PushSubscription?) = write {
        if (push != null) devices.all().filter { it.id != deviceId && it.push?.pushEndpoint() == push.endpoint }.forEach { devices.setPush(it.id, null) }
        devices.setPush(deviceId, push?.encode())
    }

    /** Forgets [endpoint] on every Device that holds it. */
    suspend fun dropPush(endpoint: String) = write {
        devices.all().filter { it.push?.pushEndpoint() == endpoint }.forEach { devices.setPush(it.id, null) }
    }

    suspend fun imported(): Boolean = receipts.get(STORE) != null

    /** Writes the Owner, every Device of [imported] with its token and the import receipt in one transaction; null when already imported. */
    suspend fun import(at: Long, imported: List<NewDevice>): Long? = write {
        if (receipts.get(STORE) != null) return@write null
        val owner = ensureOwner(at).id
        imported.forEach { put(owner, it) }
        receipts.put(ImportReceiptRow(STORE, at, imported.size.toLong()))
        imported.size.toLong()
    }

    private suspend fun ensureOwner(at: Long): UserRecord {
        users.firstWithRole(Role.Owner.name)?.let { return it.record() }
        users.put(UserRow(OWNER_ID, OWNER_NAME, Role.Owner.name, at))
        return users.firstWithRole(Role.Owner.name)!!.record()
    }

    private suspend fun put(userId: String, device: NewDevice) {
        devices.put(DeviceRow(device.id, userId, device.name, device.pairedAt, device.lastSeen, device.tools.encode(), device.expiresAt, device.push?.encode(), device.tailcatPhone))
        tokens.put(TokenRow(device.tokenId, device.tokenSha256, device.id, device.capabilities.encode(), device.pairedAt, device.expiresAt, null))
    }

    companion object {
        const val STORE = "devices"
        private const val OWNER_ID = "owner"
        private const val OWNER_NAME = "Owner"
    }
}

private fun UserRow.record() = UserRecord(id, name, Role.valueOf(role), createdAt)

private fun DeviceRow.record() = DeviceRecord(id, userId, name, pairedAt, lastSeen, tools.decode { name -> DeviceToolKind.entries.firstOrNull { it.name == name } }, expiresAt, push?.decodePush(), tailcatPhone)

private fun TokenRow.record() = TokenRecord(id, tokenSha256, deviceId, capabilities.decode { name -> Capability.entries.firstOrNull { it.name == name } }, createdAt, expiresAt, revokedAt)

private fun PushSubscription.encode() = ProtocolJson.encodeToString(PushSubscription.serializer(), this)

private fun String.decodePush() = ProtocolJson.decodeFromString(PushSubscription.serializer(), this)

private fun String.pushEndpoint() = decodePush().endpoint

private fun Set<Enum<*>>.encode() = map { it.name }.sorted().joinToString(",")

private fun <E> String.decode(entry: (String) -> E?): Set<E> = split(',').filter { it.isNotEmpty() }.mapNotNullTo(mutableSetOf(), entry)
