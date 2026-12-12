package kinuvo.server.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Entity
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.useWriterConnection
import androidx.room.immediateTransaction
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId

/** An external Session's execution binding, as its host encodes it; [body] is opaque JSON the host decodes. */
class ExecutionBindingRow(val agentId: AgentId, val sessionId: SessionId, val body: String)

@Entity(tableName = "execution_binding")
internal data class ExecutionBindingEntity(
    @PrimaryKey @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "agent_id") val agentId: String,
    val body: String,
)

@Dao
internal interface ExecutionBindingDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(row: ExecutionBindingEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(rows: List<ExecutionBindingEntity>)

    @Query("SELECT * FROM execution_binding")
    suspend fun all(): List<ExecutionBindingEntity>

    @Query("DELETE FROM execution_binding WHERE session_id = :sessionId")
    suspend fun delete(sessionId: String)
}

/** Execution bindings between a Session and an external harness connection, authoritative rows one per Session. */
class ExecutionBindingStore internal constructor(private val room: KinuvoRoomDatabase) {
    private val dao = room.executionBinding()
    private val receipts = room.importReceipt()
    private suspend fun <R> write(block: suspend () -> R): R = room.useWriterConnection { it.immediateTransaction { block() } }

    suspend fun all(): List<ExecutionBindingRow> = dao.all().map { ExecutionBindingRow(AgentId(it.agentId), SessionId(it.sessionId), it.body) }

    suspend fun put(agentId: AgentId, sessionId: SessionId, body: String) = write { dao.put(ExecutionBindingEntity(sessionId.value, agentId.value, body)) }

    suspend fun delete(sessionId: SessionId) = write { dao.delete(sessionId.value) }

    suspend fun imported(): Boolean = receipts.get(STORE) != null

    /** Writes every row of [records] and the import receipt in one transaction; null when already imported. */
    suspend fun import(at: Long, records: List<ExecutionBindingRow>): Long? = write {
        if (receipts.get(STORE) != null) return@write null
        records.map { ExecutionBindingEntity(it.sessionId.value, it.agentId.value, it.body) }.chunked(IMPORT_CHUNK).forEach { dao.put(it) }
        receipts.put(ImportReceiptRow(STORE, at, records.size.toLong()))
        records.size.toLong()
    }

    companion object {
        const val STORE = "execution"
        private const val IMPORT_CHUNK = 500
    }
}
