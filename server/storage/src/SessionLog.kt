package kinuvo.server.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlin.uuid.Uuid

/**
 * One Session log entry: [seq] is its position in the Session, [gseq] its Server-wide order, [entryId] the storage's own id;
 * [protocolId] is the entry's protocol identity within its Session and [type] (a tool call and its result share one); [body] is null once purged.
 */
@Entity(
    tableName = "session_log",
    indices = [Index("session_id", "seq", unique = true), Index("entry_id", unique = true),
        Index("session_id", "type", "protocol_id", unique = true), Index("run_id")],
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

@Dao
internal interface SessionLogDao {
    @Insert
    suspend fun append(row: SessionLogRow): Long

    @Query("SELECT * FROM session_log WHERE session_id = :sessionId AND seq > :after ORDER BY seq")
    suspend fun entries(sessionId: String, after: Long = -1): List<SessionLogRow>
}
