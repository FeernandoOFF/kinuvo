package kinuvo.server.storage

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import java.io.File
import kotlin.coroutines.CoroutineContext

internal actual fun roomBuilder(file: String?): RoomDatabase.Builder<KinuvoRoomDatabase> =
    throw UnsupportedOperationException("On Android, open the Kinuvo database with the application Context")

/** An empty database for instrumented tests, which have a [context]. */
fun KinuvoDatabase.Companion.inMemory(context: Context, queryContext: CoroutineContext): KinuvoDatabase =
    KinuvoDatabase.inMemory(Room.inMemoryDatabaseBuilder(context.applicationContext) { KinuvoRoomDatabaseConstructor.initialize() }, queryContext)

/** Android's Room needs the application [context]; [file] is an absolute path. */
suspend fun KinuvoDatabase.Companion.open(context: Context, file: String, queryContext: CoroutineContext): KinuvoDatabase {
    File(file).parentFile?.mkdirs()
    return KinuvoDatabase.open(Room.databaseBuilder(context.applicationContext, file) { KinuvoRoomDatabaseConstructor.initialize() }, queryContext, wal = true)
}
