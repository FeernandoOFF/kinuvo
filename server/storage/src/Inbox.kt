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

/** A Session's inbox, as its journalling host encodes it; [body] is opaque JSON the host decodes. */
class InboxRow(val agentId: AgentId, val sessionId: SessionId, val body: String)

@Entity(tableName = "inbox_record")
internal data class InboxRecordRow(
    @PrimaryKey @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "agent_id") val agentId: String,
    val body: String,
)

@Dao
internal interface InboxRecordDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(row: InboxRecordRow)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(rows: List<InboxRecordRow>)

    @Query("SELECT * FROM inbox_record")
    suspend fun all(): List<InboxRecordRow>

    @Query("DELETE FROM inbox_record WHERE session_id = :sessionId")
    suspend fun delete(sessionId: String)
}

/** The run inbox's authoritative rows, one per Session; the host owns what [InboxRow.body] encodes. */
class InboxStore internal constructor(private val room: KinuvoRoomDatabase) {
    private val dao = room.inboxRecord()
    private val receipts = room.importReceipt()
    private suspend fun <R> write(block: suspend () -> R): R = room.useWriterConnection { it.immediateTransaction { block() } }

    suspend fun all(): List<InboxRow> = dao.all().map { InboxRow(AgentId(it.agentId), SessionId(it.sessionId), it.body) }

    suspend fun put(agentId: AgentId, sessionId: SessionId, body: String) = write { dao.put(InboxRecordRow(sessionId.value, agentId.value, body)) }

    suspend fun delete(sessionId: SessionId) = write { dao.delete(sessionId.value) }

    suspend fun imported(): Boolean = receipts.get(STORE) != null

    /** Writes every row of [records] and the import receipt in one transaction; null when already imported. */
    suspend fun import(at: Long, records: List<InboxRow>): Long? = write {
        if (receipts.get(STORE) != null) return@write null
        records.map { InboxRecordRow(it.sessionId.value, it.agentId.value, it.body) }.chunked(IMPORT_CHUNK).forEach { dao.put(it) }
        receipts.put(ImportReceiptRow(STORE, at, records.size.toLong()))
        records.size.toLong()
    }

    companion object {
        const val STORE = "inbox"
        private const val IMPORT_CHUNK = 500
    }
}
