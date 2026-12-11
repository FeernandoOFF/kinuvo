package kinuvo.plugins.voice

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.testing.onlyIfEnv

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.models.voiceEngine
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.assertEquals

val VoiceEngineTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_TEST_ENGINE_HOME", expected = null)) {
    test("downloaded libraries start worker") {
        val home = System.getenv("KINUVO_TEST_ENGINE_HOME")?.let(::File) ?: error("KINUVO_TEST_ENGINE_HOME must be configured")
        val engine = voiceEngine(home, Sources.system().dispatchers.io)
        engine.ensure()
        val worker = Inference.bundled()
        val process = ProcessBuilder(worker.absolutePath, engine.folder.absolutePath, "probe").inheritIO().start()
        assertEquals(0, process.waitFor())
        println("Voice worker loaded downloaded sherpa/ONNX libraries and resolved all inference symbols")
    }
}
