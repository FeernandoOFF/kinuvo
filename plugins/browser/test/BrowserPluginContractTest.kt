package kinuvo.plugins.browser

import kinuvo.plugins.browser.BrowserPluginContractTestFixture.Browser

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.BrowserService
import kinuvo.server.plugin.RunContext
import kinuvo.server.plugin.ScreenGate
import kinuvo.server.plugin.instance
import kinuvo.server.plugin.ownedBy
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.browser.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlinx.serialization.json.*
import kotlin.test.*

private class BrowserPluginContractTestFixture {
    val owner = BrowserOwner(AgentId("agent"))
    val agent = Agent(AgentId("agent"), "Agent", AgentConfig(tools = listOf("browser")))
    class Browser : BrowserService {
        val gate = ScreenGate()
        val commands = mutableListOf<BrowserCommand>()
        var closed = false
        var ready = true
        override fun availability() = if (ready) CapabilityState() else
            CapabilityState.needsSetup("Install Chromium", "guides/browser-access/")
        override fun openingGate(owner: BrowserOwner) = gate
        override suspend fun gate(owner: BrowserOwner, tabId: String) = gate
        override suspend fun tabs(owner: BrowserOwner) = emptyList<BrowserTab>()
        override suspend fun command(command: BrowserCommand, user: Boolean): BrowserFrame {
            commands += command
            return BrowserFrame(BrowserTab("tab", command.owner.agentId, "Title", "https://example.test", thumbnail = "private-thumbnail"),
                "revision", screenshot = "private-screenshot", text = "Page text")
        }
        override suspend fun close() { closed = true }
    }
}

val BrowserPluginContractTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { BrowserPluginContractTestFixture() } asContextForEach {
        test("readiness hides browser instructions until runtime is available", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val browser = Browser().apply { ready = false }
                    val plugin = BrowserPlugin(browser)
                    val missing = plugin.prepare(RunContext(agent, SessionId("session")), false)
                    assertTrue(missing.catalog.all { !it.state.actionable && it.state.docsPath == "guides/browser-access/" })
                    assertNull(plugin.instructions(agent))
                    browser.ready = true
                    assertTrue(plugin.prepare(RunContext(agent, SessionId("session")), false).catalog.all { it.state.actionable })
                    assertNotNull(plugin.instructions(agent))
                }
            }
        }

        test("tools share agent ownership across sessions and do not put images in text results", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val browser = Browser()
                    val plugin = BrowserPlugin(browser)
                    assertTrue(plugin.prepare(RunContext(agent, null), false).tools.isEmpty())
                    assertTrue(plugin.prepare(RunContext(agent.copy(config = agent.config.copy(tools = emptyList())), SessionId("session")), false).tools.isEmpty())
                    val tools = plugin.prepare(RunContext(agent, SessionId("session")), false).ownedBy(plugin.instance).tools
                    val capture = tools.single { it.identity?.localId == "browser_capture" }
                    val result = capture.execute(buildJsonObject { put("tab", "tab") })
                    assertEquals(owner, browser.commands.single().owner)
                    assertFalse(result.contains("private-screenshot"))
                    assertFalse(result.contains("private-thumbnail"))
                    assertTrue(result.contains("Page text"))
                    val second = plugin.prepare(RunContext(agent, SessionId("another-session")), false).ownedBy(plugin.instance).tools
                    second.single { it.identity?.localId == "browser_capture" }.execute(buildJsonObject { put("tab", "tab") })
                    assertEquals(listOf(owner, owner), browser.commands.map { it.owner })
                    val firstGate = browser.gate(browser.commands.first().owner, "tab")
                    val secondGate = browser.gate(browser.commands.last().owner, "tab")
                    assertSame(firstGate, secondGate)
                    plugin.close()
                    assertTrue(browser.closed)
                }
            }
        }

        test("history tools only need the agent owned tab", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val browser = Browser()
                    val plugin = BrowserPlugin(browser)
                    val tools = plugin.prepare(RunContext(agent, SessionId("session")), false).ownedBy(plugin.instance).tools
                    for (name in listOf("browser_back", "browser_forward")) {
                        val tool = tools.single { it.identity?.localId == name }
                        assertEquals(Risk.Low, tool.risk)
                        tool.execute(buildJsonObject { put("tab", "tab") })
                    }
                    assertEquals(listOf(BrowserAction.Back, BrowserAction.Forward), browser.commands.map { it.action })
                    assertTrue(browser.commands.all { it.owner == owner && it.tabId == "tab" && it.text == null })
                    plugin.close()
                }
            }
        }

        test("an approval cannot survive takeover and handback", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val browser = Browser()
                    val plugin = BrowserPlugin(browser)
                    val click = plugin.prepare(RunContext(agent, SessionId("session")), false).ownedBy(plugin.instance).tools.single { it.identity?.localId == "browser_click" }
                    val bound = click.bind(buildJsonObject { put("tab", "tab"); put("ref", "e1"); put("revision", "revision") })
                    val held = browser.gate.acquire("device", 0)
                    browser.gate.release("device", held.generation)
                    assertFailsWith<IllegalStateException> { bound() }
                    assertTrue(browser.commands.isEmpty())
                }
            }
        }
    }
}
