package kinuvo.plugins.browser

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import java.io.File
import java.net.ServerSocket
import dev.kdriver.cdp.CDPException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.browser.*
import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.*

private class BrowserRecoveryTestFixture {
    val directories = TemporaryDirectories()

     fun cleanup() = directories.close()
}

val BrowserRecoveryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { BrowserRecoveryTestFixture() } closeWith { cleanup() } asContextForEach {
        test("stale interception does not stop later requests") {
            with(it) {
                finishBrowserRequest { throw CDPException("Fetch.continueRequest", -32602, "Invalid InterceptionId.", null) }
                finishBrowserRequest { throw CDPException("Fetch.failRequest", -32602, "Invalid InterceptionId.", null) }
                var continued = false
                finishBrowserRequest { continued = true }
                assertTrue(continued)
                assertFailsWith<CDPException> {
                    finishBrowserRequest { throw CDPException("Fetch.continueRequest", -32602, "Invalid parameters", null) }
                }
                assertFailsWith<CancellationException> { finishBrowserRequest { throw CancellationException() } }
            }
        }

        test("failed explicit navigation includes chrome error") {
            with(it) {
                val runtime = BrowserRuntime(directories.create("browser-error-").toFile(), Sources.system().dispatchers.io)
                val owner = BrowserOwner(AgentId("error"))
                val port = ServerSocket(0).use { it.localPort }
                try {
                    val error = assertFailsWith<IllegalStateException> {
                        runtime.command(BrowserCommand(owner, BrowserAction.Open, text = "http://127.0.0.1:$port"))
                    }
                    assertContains(error.message.orEmpty(), "net::ERR_CONNECTION_REFUSED")
                    assertTrue(runtime.tabs(owner).isEmpty())
                    assertEquals("about:blank", runtime.command(BrowserCommand(owner, BrowserAction.Open, text = "about:blank"))!!.tab.url)
                } finally { runtime.close() }
            }
        }

        test("blank tab opens and lists") {
            with(it) {
                val runtime = BrowserRuntime(directories.create("browser-blank-").toFile(), Sources.system().dispatchers.io)
                val owner = BrowserOwner(AgentId("blank"))
                try {
                    withTimeout(45_000) {
                        val opened = runtime.command(BrowserCommand(owner, BrowserAction.Open, text = "about:blank"))!!
                        assertEquals("about:blank", opened.tab.url)
                        assertEquals(listOf(opened.tab), runtime.tabs(owner))
                    }
                } finally { runtime.close() }
            }
        }

        test("failed saved navigation does not block listing or opening") {
            with(it) {
                val home = directories.create("browser-recovery-").toFile()
                val port = ServerSocket(0).use { it.localPort }
                File(home, "kdriver-tabs.json").writeText("""[{"id":"offline","owner":{"agentId":"recovery"},"url":"http://127.0.0.1:$port","control":{}}]""")
                var runtime = BrowserRuntime(home, Sources.system().dispatchers.io)
                val owner = BrowserOwner(AgentId("recovery"))
                try {
                    withTimeout(45_000) {
                        val recovered = runtime.tabs(owner).single()
                        assertEquals("offline", recovered.id)
                        assertEquals("http://127.0.0.1:$port", recovered.url.trimEnd('/'))
                        val opened = runtime.command(BrowserCommand(owner, BrowserAction.Open, text = "about:blank"))!!
                        assertEquals("about:blank", opened.tab.url)
                        assertEquals(2, runtime.tabs(owner).size)
                        runtime.close()
                        val saved = Json.parseToJsonElement(File(home, "kdriver-tabs.json").readText()).jsonArray
                        assertEquals("http://127.0.0.1:$port", saved.first().jsonObject["url"]!!.jsonPrimitive.content.trimEnd('/'))
                        runtime = BrowserRuntime(home, Sources.system().dispatchers.io)
                        assertEquals(2, runtime.tabs(owner).size)
                    }
                } finally { runtime.close() }
            }
        }
    }
}
