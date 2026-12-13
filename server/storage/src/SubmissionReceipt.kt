package kinuvo.server.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection

const val SUBMISSION_RECEIPT_LIMIT = 256
const val SUBMISSION_RECEIPT_RETENTION_MILLIS = 24 * 60 * 60 * 1000L

/** Admission identity and outcome, independent of the Session transcript. */
class SubmissionReceipt(val sessionId: String, val submissionId: String, val inputHash: String, val runId: String, val queued: Boolean, val writtenAt: Long)

@Entity(tableName = "submission_receipt", indices = [Index(value = ["session_id", "submission_id"], unique = true), Index(value = ["written_at"]), Index(value = ["session_id", "position"])])
internal data class SubmissionReceiptRow(
    @PrimaryKey(autoGenerate = true) val position: Long = 0,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "submission_id") val submissionId: String,
    @ColumnInfo(name = "input_hash") val inputHash: String,
    @ColumnInfo(name = "run_id") val runId: String,
    val queued: Boolean,
    @ColumnInfo(name = "written_at") val writtenAt: Long,
)

@Dao
internal interface SubmissionReceiptDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(row: SubmissionReceiptRow)

    @Query("SELECT * FROM submission_receipt WHERE session_id = :session AND submission_id = :submission")
    suspend fun get(session: String, submission: String): SubmissionReceiptRow?

    @Query("DELETE FROM submission_receipt WHERE written_at <= :before")
    suspend fun expire(before: Long)

    @Query("DELETE FROM submission_receipt WHERE session_id = :session AND position NOT IN (SELECT position FROM submission_receipt WHERE session_id = :session ORDER BY position DESC LIMIT :limit)")
    suspend fun trim(session: String, limit: Int)

    @Query("DELETE FROM submission_receipt WHERE session_id = :session")
    suspend fun delete(session: String)
}

class SubmissionReceiptStore internal constructor(private val room: KinuvoRoomDatabase) {
    private val dao = room.submissionReceipt()
    private suspend fun <T> write(block: suspend () -> T): T = room.useWriterConnection { it.immediateTransaction { block() } }

    suspend fun get(session: String, submission: String, now: Long): SubmissionReceipt? =
        dao.get(session, submission)?.takeIf { it.writtenAt > now - SUBMISSION_RECEIPT_RETENTION_MILLIS }?.let { SubmissionReceipt(it.sessionId, it.submissionId, it.inputHash, it.runId, it.queued, it.writtenAt) }

    suspend fun put(receipt: SubmissionReceipt) = write {
        dao.expire(receipt.writtenAt - SUBMISSION_RECEIPT_RETENTION_MILLIS)
        dao.put(SubmissionReceiptRow(sessionId = receipt.sessionId, submissionId = receipt.submissionId, inputHash = receipt.inputHash, runId = receipt.runId, queued = receipt.queued, writtenAt = receipt.writtenAt))
        dao.trim(receipt.sessionId, SUBMISSION_RECEIPT_LIMIT)
    }

    suspend fun delete(session: String) = write { dao.delete(session) }
}
