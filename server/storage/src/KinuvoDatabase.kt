package kinuvo.server.storage

import androidx.room.AutoMigration
import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor
import androidx.room.migration.Migration
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import androidx.room.useReaderConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlin.coroutines.CoroutineContext

/** The Server's operational state in one SQLite database; queries run on the context it is opened with. */
class KinuvoDatabase internal constructor(internal val room: KinuvoRoomDatabase, private val retained: Boolean = false) : AutoCloseable {
    val sessions = SessionLogStore(room)
    val inbox = InboxStore(room)
    val executionBindings = ExecutionBindingStore(room)
    val ownership = OwnershipStore(room)
    val submissions = SubmissionReceiptStore(room)
    val executionGrants = ExecutionGrantStore(room)

    suspend fun <T> transaction(block: suspend () -> T): T = room.useWriterConnection { it.immediateTransaction { block() } }

    var isOpen = true
        private set

    /** A handle on the same database whose [close] leaves it open, for tests that restart a Server over one in-memory database. */
    fun retained() = KinuvoDatabase(room, retained = true)

    override fun close() {
        isOpen = false
        if (!retained) room.close()
    }

    companion object {
        const val FILE_NAME = "kinuvo.db"

        /** Opens (creating or migrating) the database at [file] in WAL mode; Android uses its Context overload. */
        suspend fun open(file: String, queryContext: CoroutineContext): KinuvoDatabase = open(roomBuilder(file), queryContext, wal = true)

        /** An empty database for tests, e.g. on a test dispatcher; Android uses its Context overload. */
        fun inMemory(queryContext: CoroutineContext): KinuvoDatabase = inMemory(roomBuilder(null), queryContext)

        internal fun inMemory(builder: RoomDatabase.Builder<KinuvoRoomDatabase>, queryContext: CoroutineContext) =
            KinuvoDatabase(builder.configure(queryContext).build())

        internal suspend fun open(builder: RoomDatabase.Builder<KinuvoRoomDatabase>, queryContext: CoroutineContext, wal: Boolean): KinuvoDatabase {
            val room = builder.configure(queryContext).apply { if (wal) setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING) }.build()
            try { room.useReaderConnection { connection -> connection.usePrepared("SELECT 1") { it.step() } } } catch (e: Throwable) { room.close(); throw e }
            return KinuvoDatabase(room)
        }
    }
}

internal val migrations = listOf(object : Migration(5, 6) {
    override fun migrate(connection: SQLiteConnection) {
        connection.execSQL("""
            UPDATE session_log SET run_id = (
                SELECT boundary.run_id FROM session_log AS boundary
                WHERE boundary.session_id = session_log.session_id AND boundary.seq < session_log.seq
                    AND boundary.seq >= 0 AND boundary.type IN ('run_started', 'run_ended')
                ORDER BY boundary.seq DESC LIMIT 1
            ) WHERE seq >= 0 AND run_id IS NULL AND (
                SELECT boundary.type FROM session_log AS boundary
                WHERE boundary.session_id = session_log.session_id AND boundary.seq < session_log.seq
                    AND boundary.seq >= 0 AND boundary.type IN ('run_started', 'run_ended')
                ORDER BY boundary.seq DESC LIMIT 1
            ) = 'run_started'
        """.trimIndent())
    }
})

private fun RoomDatabase.Builder<KinuvoRoomDatabase>.configure(queryContext: CoroutineContext) =
    setDriver(BundledSQLiteDriver()).setQueryCoroutineContext(queryContext).addMigrations(*migrations.toTypedArray())

internal expect fun roomBuilder(file: String?): RoomDatabase.Builder<KinuvoRoomDatabase>

@Database(
    entities = [SessionLogRow::class, SessionSummaryRow::class, ImportReceiptRow::class, InboxRecordRow::class, ExecutionBindingEntity::class, UserRow::class, DeviceRow::class, TokenRow::class, SubmissionReceiptRow::class, ExecutionGrantRow::class, ExecutionGrantSessionRow::class], version = 8,
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8)],
)
@ConstructedBy(KinuvoRoomDatabaseConstructor::class)
internal abstract class KinuvoRoomDatabase : RoomDatabase() {
    abstract fun sessionLog(): SessionLogDao
    abstract fun sessionSummary(): SessionSummaryDao
    abstract fun importReceipt(): ImportReceiptDao
    abstract fun inboxRecord(): InboxRecordDao
    abstract fun executionBinding(): ExecutionBindingDao
    abstract fun users(): UserDao
    abstract fun devices(): DeviceDao
    abstract fun tokens(): TokenDao
    abstract fun submissionReceipt(): SubmissionReceiptDao
    abstract fun executionGrant(): ExecutionGrantDao
}

@Suppress("KotlinNoActualForExpect")
internal expect object KinuvoRoomDatabaseConstructor : RoomDatabaseConstructor<KinuvoRoomDatabase> {
    override fun initialize(): KinuvoRoomDatabase
}
