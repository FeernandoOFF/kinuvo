package kinuvo.server.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kotlinx.serialization.builtins.SetSerializer

class ExecutionGrantRecord(
    val identity: String,
    val id: String,
    val tokenSha256: String,
    val agentIds: Set<AgentId>,
    val expiresAt: Long,
    val phone: String? = null,
)

@Entity(tableName = "execution_grants", indices = [Index(value = ["name"], unique = true), Index(value = ["token_sha256"], unique = true)])
internal data class ExecutionGrantRow(
    @PrimaryKey val identity: String,
    val name: String,
    @ColumnInfo(name = "token_sha256") val tokenSha256: String,
    @ColumnInfo(name = "agent_ids") val agentIds: String,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
    val phone: String?,
)

@Entity(tableName = "execution_grant_sessions", foreignKeys = [ForeignKey(entity = ExecutionGrantRow::class, parentColumns = ["identity"], childColumns = ["grant_id"], onDelete = ForeignKey.CASCADE)], indices = [Index(value = ["grant_id"])])
internal data class ExecutionGrantSessionRow(
    @PrimaryKey @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "agent_id") val agentId: String,
    @ColumnInfo(name = "grant_id") val grantId: String,
)

@Dao
internal interface ExecutionGrantDao {
    @Query("SELECT * FROM execution_grants ORDER BY name")
    suspend fun all(): List<ExecutionGrantRow>

    @Query("SELECT * FROM execution_grants WHERE name = :name")
    suspend fun get(name: String): ExecutionGrantRow?

    @Query("SELECT * FROM execution_grants WHERE token_sha256 = :hash AND expires_at > :now")
    suspend fun resolve(hash: String, now: Long): ExecutionGrantRow?

    @Insert
    suspend fun insert(row: ExecutionGrantRow)

    @Update
    suspend fun update(row: ExecutionGrantRow)

    @Query("DELETE FROM execution_grants WHERE name = :name")
    suspend fun revoke(name: String)

    @Insert
    suspend fun claim(row: ExecutionGrantSessionRow)

    @Query("SELECT * FROM execution_grant_sessions WHERE session_id = :session")
    suspend fun owner(session: String): ExecutionGrantSessionRow?

    @Query("DELETE FROM execution_grant_sessions WHERE session_id = :session")
    suspend fun deleteSession(session: String)
}

class ExecutionGrantStore internal constructor(private val room: KinuvoRoomDatabase) {
    private val dao = room.executionGrant()
    private suspend fun <T> write(block: suspend () -> T): T = room.useWriterConnection { it.immediateTransaction { block() } }

    suspend fun all(): List<ExecutionGrantRecord> = dao.all().map { it.record() }

    /** Updating a live grant preserves its identity; a revoked name always starts a new one. */
    suspend fun grant(record: ExecutionGrantRecord) = write {
        val existing = dao.get(record.id)
        val row = ExecutionGrantRow(existing?.identity ?: record.identity, record.id, record.tokenSha256, encode(record.agentIds), record.expiresAt, record.phone)
        if (existing == null) dao.insert(row) else dao.update(row)
    }

    /** Renewal changes only the credential and expiry, never the scope or identity. */
    suspend fun rotate(id: String, hash: String, expiresAt: Long) = write {
        val grant = requireNotNull(dao.get(id)) { "Remote access revoked" }
        dao.update(grant.copy(tokenSha256 = hash, expiresAt = expiresAt))
    }

    suspend fun revoke(id: String) = write { dao.revoke(id) }

    suspend fun bind(hash: String, phone: String, now: Long) = write {
        val grant = requireNotNull(dao.resolve(hash, now)) { "Remote access revoked" }
        dao.update(grant.copy(phone = phone))
    }

    /** Joins the caller's surrounding database transaction, including a Session creation. */
    suspend fun claim(hash: String, agent: AgentId, session: SessionId, now: Long) = write {
        val grant = requireNotNull(dao.resolve(hash, now)) { "Remote access revoked" }
        require(agent in grant.record().agentIds) { "Remote access revoked" }
        dao.claim(ExecutionGrantSessionRow(session.value, agent.value, grant.identity))
    }

    suspend fun owns(hash: String, agent: AgentId, session: SessionId, now: Long): Boolean = write {
        val grant = dao.resolve(hash, now) ?: return@write false
        val owner = dao.owner(session.value) ?: return@write false
        owner.grantId == grant.identity && owner.agentId == agent.value && agent in grant.record().agentIds
    }
}

private val agentsSerializer = SetSerializer(AgentId.serializer())
private fun encode(agents: Set<AgentId>) = ProtocolJson.encodeToString(agentsSerializer, agents)
private fun ExecutionGrantRow.record() = ExecutionGrantRecord(identity, name, tokenSha256, ProtocolJson.decodeFromString(agentsSerializer, agentIds), expiresAt, phone)
