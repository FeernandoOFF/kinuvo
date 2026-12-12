package kinuvo.providers.litert

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.testing.onlyIfEnv

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.assertTrue

val NativeEngineTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_TEST_ENGINE_HOME", expected = null)) {
    test("downloads and loads jni") {
        val home = System.getenv("KINUVO_TEST_ENGINE_HOME")?.let(::File) ?: error("KINUVO_TEST_ENGINE_HOME must be configured")
        val engine = nativeEngine(home, Sources.system().dispatchers.io)
        engine.ensure {}
        assertTrue(engine.installed)
        engine.load()
        val loader = Class.forName("com.google.ai.edge.litertlm.NativeLibraryLoader")
        loader.getMethod("load").invoke(loader.getField("INSTANCE").get(null))
        println("Downloaded LiteRT JNI loaded and upstream nativeCheckLoaded passed")
    }
}
