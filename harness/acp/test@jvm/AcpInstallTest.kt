package kinuvo.harness.acp

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlinx.coroutines.*
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

val AcpInstallTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("keeps the output and reports failures") {
        assertEquals(true to "done", runInstall(listOf("/bin/sh", "-c", "echo done"), 10_000, Sources.system().dispatchers.io).let { it.ok to it.output })
        assertEquals(false to "Exited with code 3", runInstall(listOf("/bin/sh", "-c", "exit 3"), 10_000, Sources.system().dispatchers.io).let { it.ok to it.output })
        assertFalse(runInstall(listOf("/no/such/installer"), 10_000, Sources.system().dispatchers.io).ok)
    }

    test("a timeout kills the process tree, even a child holding the output") {
        val took = measureTime {
            val result = runInstall(listOf("/bin/sh", "-c", "echo started; sleep 30 & sleep 30"), 500, Sources.system().dispatchers.io)
            assertFalse(result.ok)
            assertTrue("started" in result.output && "Timed out" in result.output, result.output)
        }
        assertTrue(took < 10.seconds, "took $took")
    }

    test("cancellation unblocks") {
        val took = measureTime {
            coroutineScope {
                val job = launch { runInstall(listOf("/bin/sh", "-c", "sleep 30 & sleep 30"), 60_000, Sources.system().dispatchers.io) }
                delay(300)
                job.cancelAndJoin()
            }
        }
        assertTrue(took < 10.seconds, "took $took")
    }

    test("a cancel that lands as the installer starts still kills it") {
        coroutineScope {
            val job = launch(start = CoroutineStart.UNDISPATCHED) { runInstall(listOf("/bin/sh", "-c", "sleep 4242"), 60_000, Sources.system().dispatchers.io) }
            job.cancel()
        }
        fun running() = ProcessHandle.current().descendants().anyMatch { it.info().commandLine().orElse("").contains("4242") }
        withTimeout(5.seconds) { while (running()) delay(50) }
    }
}
