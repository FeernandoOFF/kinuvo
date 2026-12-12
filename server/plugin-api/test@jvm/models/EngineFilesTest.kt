package kinuvo.server.plugin.models

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import kinuvo.testing.onlyIfEnv
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.protocol.voice.ModelFile
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import java.security.MessageDigest
import java.io.File
import kotlin.test.*

private class EngineFilesTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val EngineFilesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { EngineFilesTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("downloads and verifies engines", testConfig = TestConfig.onlyIfEnv("KINUVO_TEST_ENGINE_HOME", expected = null)) {
            with(it) {
                val home = File(System.getenv("KINUVO_TEST_ENGINE_HOME"))
                for (engine in listOf(liteRtEngine(home, Sources.system().dispatchers.io), voiceEngine(home, Sources.system().dispatchers.io))) {
                    var done = 0L
                    engine.ensure { done = it }
                    assertEquals(engine.download.bytes, done)
                    assertTrue(engine.installed)
                    engine.download.payload.forEach { (name, size) -> assertEquals(size, File(engine.folder, name).length()) }
                    println("Verified ${engine.download.id}: ${engine.folder}")
                }
            }
        }

        test("concurrent setup reuses verified payload and detects damage") {
            with(it) {
                val home = temporaryDirectories.create("engine-receipt").toFile()
                try {
                    val bytes = "engine payload".toByteArray()
                    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    val engine = EngineFiles(home, Sources.system().dispatchers.io, ModelDownload("test-1", listOf(ModelFile("native", "https://127.0.0.1:1/native", bytes.size.toLong(), hash))))
                    File(home, "engines/test-1.part/native").apply { parentFile.mkdirs(); writeBytes(bytes) }
                    listOf(async { engine.ensure() }, async { engine.ensure() }).awaitAll()
                    assertTrue(engine.installed)
                    engine.ensure { assertEquals(bytes.size.toLong(), it) }
                    File(engine.folder, "native").appendText("damage")
                    assertFalse(engine.installed)
                } finally { home.deleteRecursively() }
            }
        }

        test("missing engine fails clearly offline") {
            with(it) {
                val home = temporaryDirectories.create("engine-offline").toFile()
                try {
                    val engine = EngineFiles(home, Sources.system().dispatchers.io, ModelDownload("offline-1", listOf(ModelFile("native", "https://127.0.0.1:1/native", 1, "invalid"))))
                    val failure = assertFailsWith<IllegalStateException> { engine.ensure() }
                    assertContains(failure.message.orEmpty(), "Connect to the internet and retry")
                    assertFalse(engine.installed)
                } finally { home.deleteRecursively() }
            }
        }
    }
}
