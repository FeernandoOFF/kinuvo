package kinuvo.plugins.voice

import kinuvo.sources.Sources
import kinuvo.sources.system
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.coroutines.*
import kotlin.test.*

private class InferenceTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val InferenceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { InferenceTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("cancellation kills and reaps worker before returning") {
            with(it) {
                if (!java.io.File("/bin/sh").canExecute() || !Inference(java.io.File("/bin/sh"), Sources.system().dispatchers.io).supported) return@test
                val root = temporaryDirectories.create("voice-cancel").toFile()
                val pid = root.resolve("pid")
                val worker = root.resolve("worker").apply {
                    writeText("#!/bin/sh\necho $$ > '${pid.path}'\nexec /bin/sleep 30\n")
                    setExecutable(true)
                }
                try {
                    val job = launch { Inference(worker, Sources.system().dispatchers.io).run("synthesize", root, "en", "tiny", byteArrayOf()) }
                    withTimeout(5000) { while (!pid.exists() || pid.length() == 0L) delay(10) }
                    val handle = ProcessHandle.of(pid.readText().trim().toLong()).orElseThrow()
                    withTimeout(5000) { job.cancelAndJoin() }
                    assertFalse(handle.isAlive)
                } finally { root.deleteRecursively() }
            }
        }

        test("rejects unbounded and malformed pcm before inference") {
            with(it) {
                assertFailsWith<IllegalArgumentException> { Inference.pcmToFloat(byteArrayOf()) }
                assertFailsWith<IllegalArgumentException> { Inference.pcmToFloat(byteArrayOf(1)) }
                assertFailsWith<IllegalArgumentException> { Inference.pcmToFloat(ByteArray(960002)) }
                assertEquals(4, Inference.pcmToFloat(byteArrayOf(0, 0)).size)
            }
        }
    }
}
