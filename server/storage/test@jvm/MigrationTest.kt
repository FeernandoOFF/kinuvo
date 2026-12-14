package kinuvo.server.storage

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.execSQL
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import java.nio.file.Files
import kotlin.io.path.Path
import kotlin.io.path.deleteRecursively
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.nameWithoutExtension
import kotlin.test.assertTrue
import kotlin.test.assertEquals

val MigrationTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("version 5 backfills only positions after a retained run start") {
        val directory = Files.createTempDirectory("kinuvo-attribution-migration")
        try {
            val helper = MigrationTestHelper(Path("schemas"), directory.resolve(KinuvoDatabase.FILE_NAME), BundledSQLiteDriver(), KinuvoRoomDatabase::class, databaseFactory = { KinuvoRoomDatabaseConstructor.initialize() })
            helper.createDatabase(5).use { db ->
                val rows = listOf(
                    Triple("user", null, "orphan"), Triple("run_ended", "missing", "unmatched"), Triple("assistant", null, "outside"),
                    Triple("run_started", "r", "start"), Triple("user", null, "input"), Triple("assistant", null, "reply"),
                    Triple("run_ended", "r", "end"), Triple("assistant", null, "after"), Triple("run_started", "open", "open-start"), Triple("user", null, "open-input"),
                )
                rows.forEachIndexed { index, (type, run, id) ->
                    val runSql = run?.let { "'$it'" } ?: "NULL"
                    db.execSQL("INSERT INTO session_log(session_id, seq, entry_id, type, protocol_id, run_id, body) VALUES ('s', $index, '$id', '$type', NULL, $runSql, '{}')")
                }
                db.execSQL("INSERT INTO session_log(session_id, seq, entry_id, type, protocol_id, run_id, body) VALUES ('foreign', 0, 'foreign', 'assistant', NULL, NULL, '{}')")
            }
            helper.runMigrationsAndValidate(6, migrations).use { db ->
                db.prepare("SELECT run_id FROM session_log WHERE session_id = 's' ORDER BY seq").use { statement ->
                    val actual = buildList { while (statement.step()) add(if (statement.isNull(0)) null else statement.getText(0)) }
                    assertEquals(listOf(null, "missing", null, "r", "r", "r", "r", null, "open", "open"), actual)
                }
                db.prepare("SELECT run_id FROM session_log WHERE session_id = 'foreign'").use { statement ->
                    assertTrue(statement.step())
                    assertTrue(statement.isNull(0))
                }
            }
        } finally {
            @OptIn(kotlin.io.path.ExperimentalPathApi::class) directory.deleteRecursively()
        }
    }

    test("every exported schema migrates to the current version") {
        val schemas = Path("schemas")
        val versions = schemas.resolve(KinuvoRoomDatabase::class.qualifiedName!!).listDirectoryEntries("*.json").map { it.nameWithoutExtension.toInt() }.sorted()
        val current = versions.last()
        assertTrue(versions.isNotEmpty())
        for (version in versions) {
            val directory = Files.createTempDirectory("kinuvo-migration")
            try {
                val helper = MigrationTestHelper(schemas, directory.resolve(KinuvoDatabase.FILE_NAME), BundledSQLiteDriver(), KinuvoRoomDatabase::class, databaseFactory = { KinuvoRoomDatabaseConstructor.initialize() })
                helper.createDatabase(version).close()
                helper.runMigrationsAndValidate(current, migrations).close()
            } finally {
                @OptIn(kotlin.io.path.ExperimentalPathApi::class) directory.deleteRecursively()
            }
        }
    }
}
