package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull

private class FilePreferencesTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val FilePreferencesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { FilePreferencesTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("keeps every key in one file") {
            with(it) {
                val dir = File(temporaryDirectories.create("desktop").toFile(), "nested")
                val prefs = FilePreferences(dir)
                assertNull(prefs["view"])
                prefs["view"] = "{}"
                assertEquals("{}", FilePreferences(dir)["view"])
                prefs["current"] = "local"
                assertEquals(listOf("desktop.json"), dir.list()!!.toList())
                prefs["view"] = null
                assertNull(FilePreferences(dir)["view"])
                assertEquals("local", FilePreferences(dir)["current"])
            }
        }
    }
}
