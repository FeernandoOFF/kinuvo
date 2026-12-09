package kinuvo.plugins.cua

import kinuvo.plugins.cua.KeepAwakeTestFixture.FakeProcess

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.device.Platform
import kotlin.test.*

private class KeepAwakeTestFixture {
    class FakeProcess : Process() {
        private var alive = true
        override fun isAlive() = alive
        override fun destroy() { alive = false }
        override fun waitFor() = 0
        override fun exitValue() = 0
        override fun getOutputStream() = error("unused")
        override fun getInputStream() = error("unused")
        override fun getErrorStream() = error("unused")
    }
}

val KeepAwakeTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { KeepAwakeTestFixture() } asContextForEach {
        test("refresh and release use the injected runner") {
            with(it) {
                var time = 0L
                val processes = mutableListOf<FakeProcess>()
                val awake = KeepAwake(Platform.Windows, start = { FakeProcess().also(processes::add) }, now = { time })
                awake.update(true)
                awake.update(true)
                assertEquals(1, processes.size)
                time = 5_000_000_000L
                awake.update(true)
                assertFalse(processes.first().isAlive)
                assertTrue(processes.last().isAlive)
                awake.update(false)
                assertFalse(processes.last().isAlive)
            }
        }
    }
}
