package kinuvo.server.storage

import androidx.room.Room
import androidx.room.RoomDatabase

internal actual fun roomBuilder(file: String?): RoomDatabase.Builder<KinuvoRoomDatabase> =
    if (file == null) Room.inMemoryDatabaseBuilder { KinuvoRoomDatabaseConstructor.initialize() }
    else Room.databaseBuilder(file) { KinuvoRoomDatabaseConstructor.initialize() }
