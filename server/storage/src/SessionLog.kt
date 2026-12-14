package kinuvo.server.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlin.uuid.Uuid

/**
 * One Session log entry: [seq] is its position in the Session, [gseq] its Server-wide order, [entryId] the storage's own id;
 * [protocolId] is the entry's protocol identity within its Session (a tool call and its result share one); [body] is null once purged.
 * A tombstone has a negative [seq], so it takes no position, and names the positions it discards in its [body].
 */
@Entity(
    tableName = "session_log",
    indices = [Index("session_id", "seq", unique = true), Index("entry_id", unique = true),
        Index("session_id", "protocol_id"), Index("run_id")],
)
internal data class SessionLogRow(
    @PrimaryKey(autoGenerate = true) val gseq: Long = 0,
    @ColumnInfo(name = "session_id") val sessionId: String,
    val seq: Long,
    @ColumnInfo(name = "entry_id") val entryId: String = Uuid.random().toString(),
    val type: String,
    @ColumnInfo(name = "protocol_id") val protocolId: String?,
    @ColumnInfo(name = "run_id") val runId: String?,
    val body: String?,
)

/** What a Session list and a Session's header show, maintained from its log by [SessionProjection]. */
@Entity(tableName = "session_summary", indices = [Index("agent_id")])
internal data class SessionSummaryRow(
    @PrimaryKey @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "agent_id") val agentId: String,
    val title: String?,
    val task: String?,
    val answered: Boolean,
    val routine: String?,
    val settings: String,
    val details: String,
    val entries: Int,
)

/** Written in the transaction that imports a store, so a store with a receipt never imports again. */
@Entity(tableName = "import_receipt")
internal data class ImportReceiptRow(
    @PrimaryKey val store: String,
    @ColumnInfo(name = "imported_at") val importedAt: Long,
    val entries: Long,
)

@Dao
internal interface SessionLogDao {
    @Insert
    suspend fun append(row: SessionLogRow): Long

    @Insert
    suspend fun append(rows: List<SessionLogRow>)

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId AND seq >= :after AND seq < :cutoff ORDER BY seq LIMIT :limit")
    suspend fun range(sessionId: String, after: Int, cutoff: Int, limit: Int): List<SessionLogRow>

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId AND seq >= 0 AND type IN ('run_started', 'run_ended') ORDER BY seq DESC LIMIT 1")
    suspend fun boundary(sessionId: String): SessionLogRow?

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId AND seq > :after ORDER BY seq")
    suspend fun entries(sessionId: String, after: Long = -1): List<SessionLogRow>

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId ORDER BY seq")
    suspend fun withTombstones(sessionId: String): List<SessionLogRow>

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId AND seq < 0 ORDER BY seq")
    suspend fun tombstones(sessionId: String): List<SessionLogRow>

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId AND protocol_id IN (:protocolIds) AND seq >= 0 ORDER BY seq")
    suspend fun byProtocolId(sessionId: String, protocolIds: List<String>): List<SessionLogRow>

    @Query("SELECT COUNT(*) FROM session_log WHERE session_id = :sessionId AND seq >= 0")
    suspend fun positions(sessionId: String): Int

    @Query("SELECT COALESCE(MIN(seq), 0) - 1 FROM session_log WHERE session_id = :sessionId AND seq < 0")
    suspend fun nextTombstone(sessionId: String): Long

    @Query("DELETE FROM session_log WHERE session_id = :sessionId")
    suspend fun delete(sessionId: String)

    @Query("SELECT * FROM session_log WHERE seq < 0 AND body IS NOT NULL")
    suspend fun allTombstones(): List<SessionLogRow>

    @Query("UPDATE session_log SET body = NULL WHERE session_id = :sessionId AND seq IN (:positions) AND body IS NOT NULL")
    suspend fun purge(sessionId: String, positions: List<Long>): Int

    @Query("SELECT COUNT(*) FROM session_log")
    suspend fun count(): Long
}

@Dao
internal interface SessionSummaryDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(row: SessionSummaryRow)

    @Query("SELECT * FROM session_summary WHERE session_id = :sessionId")
    suspend fun get(sessionId: String): SessionSummaryRow?

    @Query("SELECT * FROM session_summary WHERE agent_id = :agentId")
    suspend fun forAgent(agentId: String): List<SessionSummaryRow>

    @Query("SELECT * FROM session_summary")
    suspend fun all(): List<SessionSummaryRow>

    @Query("DELETE FROM session_summary WHERE session_id = :sessionId")
    suspend fun delete(sessionId: String)
}

@Dao
internal interface ImportReceiptDao {
    @Insert
    suspend fun put(row: ImportReceiptRow)

    @Query("SELECT * FROM import_receipt WHERE store = :store")
    suspend fun get(store: String): ImportReceiptRow?
}
