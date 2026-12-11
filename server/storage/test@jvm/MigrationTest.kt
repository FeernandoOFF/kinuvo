package kinuvo.server.storage

import androidx.room.testing.MigrationTestHelper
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

val MigrationTest by testSuite(testConfig = TestConfig.testScope(false)) {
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
