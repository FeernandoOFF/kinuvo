package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.device.Platform
import kinuvo.ui.session.*
import kotlin.test.*

val DesktopLinuxSpeechTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("builds commands without shell interpolation") {
        val text = "--hello; $(echo test)"
        assertEquals(listOf("spd-say", "-w", "-l", "pt", "--", text), linuxSpeechCommand("spd-say", text, "pt"))
        assertEquals(listOf("espeak-ng", "-v", "en", "--", text), linuxSpeechCommand("espeak-ng", text, "en"))
    }

    test("linux selection reports recognition unavailable") {
        desktopSpeechTransport(Platform.Linux).use { transport ->
            assertIs<LinuxSpeechTransport>(transport)
            transport.send("""{"op":"authorize","id":1}""")
            assertContains(transport.poll().orEmpty(), "downloaded Whisper")
        }
    }

    test("missing programs give installation hint") {
        val commands = mutableListOf<List<String>>()
        val pending = java.util.concurrent.Executors.newSingleThreadExecutor()
        LinuxSpeechTransport(pending = pending, run = { commands.add(it); throw java.io.IOException("missing") }, language = "fr").use { transport ->
            transport.send("""{"op":"speak","id":1,"text":"Bonjour"}""")
            pending.submit {}.get(5, java.util.concurrent.TimeUnit.SECONDS)
            val event = transport.poll()
            assertContains(event.orEmpty(), "Install speech-dispatcher or espeak-ng")
            assertEquals(listOf("spd-say", "espeak-ng"), commands.map { it.first() })
        }
    }

    test("non mac audio does not launch native speech") {
        for (platform in listOf(Platform.Windows, Platform.Linux)) {
            val engine = DesktopSpeechEngine(platform = platform, launch = { error("Native helper must not launch") })
            assertTrue(engine.audioSupported)
            var authorized = false
            engine.authorizeAudio { assertNull(it); authorized = true }
            assertTrue(authorized)
            engine.stop()
        }
    }

    test("capture uses signed little endian mono pcm16") {
        assertEquals(16000f, captureFormat.sampleRate)
        assertEquals(16, captureFormat.sampleSizeInBits)
        assertEquals(1, captureFormat.channels)
        assertFalse(captureFormat.isBigEndian)
        assertEquals(32768, pcmPeak(byteArrayOf(0, 0, 0, -128)))
        assertEquals(32767, pcmPeak(byteArrayOf(-1, 127)))
    }
}
