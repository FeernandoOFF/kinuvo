package kinuvo.ui

import kinuvo.testing.onlyIfEnv

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.ui.session.DesktopSpeechEngine
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.*

private class DesktopNativeSpeechTestFixture {
    val uiThread = runBlocking(Dispatchers.Main) { Thread.currentThread() }
}

val DesktopNativeSpeechTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_TEST_NATIVE_SPEECH", expected = null)) {
    testFixture { DesktopNativeSpeechTestFixture() } asContextForEach {
        test("native bridge reports invalid wav on the ui thread") {
            with(it) {
                val resources = System.getenv("KINUVO_TEST_NATIVE_SPEECH") ?: error("KINUVO_TEST_NATIVE_SPEECH must be configured")
                assertTrue(File(resources, "libKinuvoSpeech.dylib").isFile, "Build the macOS speech library first")
                val previous = System.getProperty("compose.application.resources.dir")
                System.setProperty("compose.application.resources.dir", resources)
                try {
                    val failed = CountDownLatch(1)
                    val speech = DesktopSpeechEngine()
                    runBlocking(Dispatchers.Main) {
                        speech.play(byteArrayOf(1, 2, 3), { fail("Invalid WAV completed") }, {
                            assertTrue(Thread.currentThread() === uiThread)
                            failed.countDown()
                        })
                    }
                    assertTrue(failed.await(10, TimeUnit.SECONDS), "No native event returned through the JVM bridge")
                    runBlocking(Dispatchers.Main) { speech.stop() }
                } finally {
                    if (previous == null) System.clearProperty("compose.application.resources.dir")
                    else System.setProperty("compose.application.resources.dir", previous)
                }
            }
        }
    }
}
