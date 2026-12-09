@file:OptIn(ExperimentalTestApi::class)

package kinuvo.ui.e2e

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.browser.BrowserTab
import kinuvo.testing.server.FakeBrowser
import kinuvo.testing.server.FakeBrowserPlugin

private class SidePanelFlowTestFixture {
    val browser = FakeBrowserPlugin(FakeBrowser(listOf(BrowserTab("tab-docs", AgentId("e2e"), "Kinuvo docs", "https://docs.kinuvo.dev"))))

    /** Drags the edge of a panel [from] dp wide by [dx] dp in steps, a screenshot at each. */
    suspend fun AppTest.drag(from: Float, dx: Float, name: String) {
        val d = ui.density.density
        val steps = 6
        var x = 0f
        ui.onRoot().performMouseInput {
            x = width - (44f + 1f + from + 4f) * d
            moveTo(Offset(x, height / 2f))
            press()
        }
        repeat(steps) { i ->
            ui.onRoot().performMouseInput { moveTo(Offset(x + dx * d * (i + 1) / steps, height / 2f)) }
            screenshot("$name-${i + 1}")
        }
        ui.onRoot().performMouseInput { release() }
        settle()
    }
}

val SidePanelFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SidePanelFlowTestFixture() } asContextForEach {
        test("agent settings open in the side panel and collapse to its strip") {
            with(it) {
                appTest("side-panel", desktop = true) {
                    sendFirstMessage()
                    await(reply)
                    tap("E2E Agent's settings")
                    await("Agent settings for every Session")
                    screenshot("agent-settings")
                    tap("Collapse panel")
                    gone("Agent settings for every Session")
                    await("Expand panel")
                    screenshot("collapsed")
                    tap("Expand panel")
                    await("Agent settings for every Session")
                }
            }
        }

        test("tabs switch resize and hide on home") {
            with(it) {
                appTest("side-panel-tabs", plugins = listOf(browser), desktop = true, script = {
                    on("Make a report") {
                        toolCall("artifact", """{"action":"create","title":"Weekly report","type":"md","content":"# Weekly report\n\n- Shipped the **Side panel**\n- Browser, Computer and Artifact tabs\n- Drag to resize, collapse to the strip"}""")
                        reply("Saved the weekly report.")
                    }
                }) {
                    pair()
                    tap("Message")
                    type("Make a report")
                    tap("Send")
                    await("Saved the weekly report.")
                    screenshot("chat")
                    tap(label("^Open$") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                    await("Drag to resize, collapse to the strip")
                    screenshot("artifact-tab")
                    tap("Browser")
                    await("Kinuvo docs")
                    screenshot("browser-tab")
                    tap("E2E Agent's settings")
                    await("Agent settings for every Session")
                    screenshot("three-tabs")
                    tap(hasContentDescription("Weekly report") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
                    screenshot("switched-to-artifact")
                    drag(420f, -240f, "wider")
                    drag(508f, 600f, "narrower")
                    await("Expand panel")
                    screenshot("collapsed")
                    tap("Expand panel")
                    screenshot("expanded")
                    tap("Home")
                    gone("Expand panel")
                    gone("Collapse panel")
                    screenshot("home-hides-panel")
                }
            }
        }

        test("strip close keeps an artifact draft") {
            with(it) {
                appTest("side-panel-draft", desktop = true, script = {
                    on("Make a report") {
                        toolCall("artifact", """{"action":"create","title":"Weekly report","type":"md","content":"# Weekly report"}""")
                        reply("Saved the weekly report.")
                    }
                }) {
                    pair()
                    tap("Message")
                    type("Make a report")
                    tap("Send")
                    await("Saved the weekly report.")
                    tap(label("^Open$") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
                    tap("Edit")
                    await("Cancel")
                    gone("Close artifact")
                    val tab = hasContentDescription("Weekly report") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)
                    await(tab).performMouseInput { moveTo(center) }
                    settle()
                    tap("Close Weekly report")
                    await("Cancel")
                    screenshot("draft-kept")
                    tap("Cancel")
                    await(tab).performMouseInput { moveTo(center) }
                    settle()
                    tap("Close Weekly report")
                    gone("Close Weekly report")
                    until("the tab to close") { ui.onAllNodes(tab).fetchSemanticsNodes().isEmpty() }
                }
            }
        }
    }
}
