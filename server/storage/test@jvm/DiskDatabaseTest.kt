@file:RealTime

package kinuvo.server.storage

import androidx.room.useReaderConnection
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.testing.RealTime
import kotlinx.coroutines.Dispatchers
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Real files and threads: WAL and closing need the disk database. */
@OptIn(ExperimentalPathApi::class)
val DiskDatabaseTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a disk database runs in WAL mode and refuses queries after closing") {
        val directory = Files.createTempDirectory("kinuvo-database")
        try {
            val database = KinuvoDatabase.open(directory.resolve(KinuvoDatabase.FILE_NAME).toString(), Dispatchers.IO)
            database.use {
                val mode = it.room.useReaderConnection { connection -> connection.usePrepared("PRAGMA journal_mode") { s -> s.step(); s.getText(0) } }
                assertEquals("wal", mode)
            }
            assertFailsWith<Exception> { database.room.sessionLog().entries("a") }
        } finally {
            directory.deleteRecursively()
        }
    }
}
