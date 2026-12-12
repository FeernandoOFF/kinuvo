package kinuvo.server.jvm

import kinuvo.sources.Sources
import kinuvo.sources.system
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import kinuvo.testing.onlyIfEnv
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kinuvo.testing.harness.awaitValue
import kinuvo.testing.harness.awaitCondition
import kinuvo.client.KinuvoClient
import kinuvo.providers.codex.CodexAuth
import kinuvo.providers.codex.CodexProvider
import kinuvo.server.providers.ModelProviders
import kinuvo.server.plugin.PrivateFile
import kinuvo.plugins.voice.DownloadedVoice
import kinuvo.protocol.*
import kinuvo.protocol.device.*
import kinuvo.protocol.voice.*
import kotlinx.coroutines.*
import kotlinx.io.files.Path
import kotlin.test.*

private class ServerVoiceTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val ServerVoiceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServerVoiceTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("real server downloads cancels and runs native inference", testConfig = TestConfig.onlyIfEnv("KINUVO_TEST_SERVER_VOICE_INFERENCE")) {
            with(it) {
                val home = temporaryDirectories.create("server-voice-inference").toFile()
                val jar = System.getenv("KINUVO_TEST_VOICE_JAR")
                val server = if (jar == null) JvmServerHost(JvmAgentRuntime(Path(home.path))) else null
                val process = jar?.let { ProcessBuilder(java.io.File(System.getProperty("java.home"), "bin/java").path, "-jar", it, "serve", "--host", "127.0.0.1", "--port", "0")
                    .apply { environment()["KINUVO_HOME"] = home.path; environment().remove("KINUVO_EMBEDDED_PORT"); environment().remove("KINUVO_VOICE_WORKER") }
                    .redirectErrorStream(true).redirectOutput(home.resolve("server.log")).start() }
                val local = if (server != null) LocalServer("127.0.0.1", server.start("127.0.0.1", 0, schedule = false), server.auth.sessionToken(), ProcessHandle.current().pid())
                    else awaitValue("the packaged Server", 30.seconds, 50.milliseconds) {
                        check(process!!.isAlive) { home.resolve("server.log").readText() }
                        LocalServer.read(Path(home.path))
                    }
                val port = local.port
                val owner = KinuvoClient("ws://127.0.0.1:$port/ws", "owner", token = local.token)
                var paired: KinuvoClient? = null
                try {
                    owner.connect()
                    owner.call(VoiceOperations.Download, "whisper-tiny")
                    awaitCondition("the download to start", 60.seconds, 50.milliseconds) { owner.call(VoiceOperations.Models, Unit).downloaded >= 65536 }
                    owner.call(VoiceOperations.CancelDownload, Unit)
                    awaitCondition("the download to cancel", 15.seconds, 50.milliseconds) { owner.call(VoiceOperations.Models, Unit).downloading == null }
                    assertFalse(home.resolve("server-voice/models/whisper-tiny.part").exists())
                    for (id in listOf("whisper-tiny", "supertonic-3")) {
                        owner.call(VoiceOperations.Download, id)
                        awaitCondition("$id to install", 300.seconds, 200.milliseconds) {
                            val state = owner.call(VoiceOperations.Models, Unit)
                            assertNull(state.error)
                            (state.downloading == null).also { if (it) assertTrue(id in state.installed) }
                        }
                    }
                    owner.call(VoiceOperations.Select, VoiceSelection(VoiceModelKind.Transcription, "whisper-tiny"))
                    owner.call(VoiceOperations.Select, VoiceSelection(VoiceModelKind.Synthesis, "supertonic-3"))
                    val code = owner.call(DeviceOperations.Pairing, PairingParams())
                    paired = KinuvoClient("ws://127.0.0.1:$port/ws", "paired", pairingCode = code.code)
                    assertTrue(paired.connect().capabilities.voice.transcriber)
                    val clip = paired.call(VoiceOperations.Synthesize, SynthesizeParams("Hello world. This is a test of the voice system."))
                    val wav = kotlin.io.encoding.Base64.decode(clip.base64)
                    assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
                    val buffer = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val rate = buffer.getInt(24)
                    val samples = (wav.size - 44) / 2
                    val pcm = java.nio.ByteBuffer.allocate((samples.toLong() * 16000 / rate * 2).toInt()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    for (n in 0 until pcm.capacity() / 2) pcm.putShort(buffer.getShort(44 + (n.toLong() * rate / 16000).toInt() * 2))
                    val recording = java.nio.ByteBuffer.allocate(44 + pcm.capacity()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .put("RIFF".toByteArray()).putInt(36 + pcm.capacity()).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
                        .putInt(16000).putInt(32000).putShort(2).putShort(16).put("data".toByteArray()).putInt(pcm.capacity()).put(pcm.array())
                    val text = paired.call(VoiceOperations.Transcribe, TranscribeParams(kotlin.io.encoding.Base64.encode(recording.array())))
                    assertTrue("hello" in text.lowercase() && "world" in text.lowercase(), text)
                    owner.call(VoiceOperations.Remove, "whisper-tiny")
                    assertFalse(paired.call(VoiceOperations.Setup, Unit).transcriber)
                } finally { paired?.close(); owner.close(); server?.stop(); process?.destroy(); process?.waitFor(); home.deleteRecursively() }
            }
        }

        test("server owns settings and ordinary devices only get inference") {
            with(it) {
                val home = temporaryDirectories.create("server-voice-test").toFile()
                val codexAuth = CodexAuth(Sources.system(), PrivateFile(Path(home.path, "codex-auth.json")))
                val server = JvmServerHost(JvmAgentRuntime(Path(home.path), providers = ModelProviders.of(CodexProvider(codexAuth))))
                val port = server.start("127.0.0.1", 0, schedule = false)
                val address = "ws://127.0.0.1:$port/ws"
                val owner = KinuvoClient(address, "owner", token = server.auth.sessionToken())
                val second = KinuvoClient(address, "second", token = server.auth.sessionToken())
                var ordinary: KinuvoClient? = null
                try {
                    owner.connect(); second.connect()
                    owner.call(VoiceOperations.Language, "fr")
                    assertEquals("fr", second.call(VoiceOperations.Models, Unit).language)
                    assertEquals(setOf("whisper-tiny", "whisper-base", "supertonic-3"), owner.call(VoiceOperations.Models, Unit).models.map { it.id }.toSet())
                    assertFails { owner.call(VoiceOperations.Select, VoiceSelection(VoiceModelKind.Transcription, "whisper-tiny")) }
                    val pairing = owner.call(DeviceOperations.Pairing, PairingParams())
                    ordinary = KinuvoClient(address, "ordinary", pairingCode = pairing.code)
                    ordinary.connect()
                    assertEquals(VoiceSetup(), ordinary.call(VoiceOperations.Setup, Unit))
                    assertFails { ordinary.call(VoiceOperations.Models, Unit) }
                    assertFails { ordinary.call(VoiceOperations.Language, "en") }
                    assertFails { ordinary.call(VoiceOperations.Download, "whisper-tiny") }
                    assertFails { ordinary.call(VoiceOperations.CancelDownload, Unit) }
                    assertFails { ordinary.call(VoiceOperations.Remove, "whisper-tiny") }
                    assertFails { ordinary.call(VoiceOperations.Select, VoiceSelection(VoiceModelKind.Transcription)) }
                    assertFails { ordinary.call(VoiceOperations.Transcribe, TranscribeParams("")) }
                } finally { ordinary?.close(); second.close(); owner.close(); server.stop() }
                val restarted = DownloadedVoice(home, Sources.system())
                try { assertEquals("fr", restarted.state().language) } finally { restarted.close(); home.deleteRecursively() }
            }
        }
    }
}
