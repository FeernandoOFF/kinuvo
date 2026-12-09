package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.panel.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kotlin.test.*

private class SidePanelTestFixture {
    val echo = PanelTab.Browser(AgentId("echo"))
}

val SidePanelTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SidePanelTestFixture() } asContextForEach {
        test("opening shows the tab once and expands") {
            with(it) {
                val panel = SidePanelViewModel()
                panel.collapse(true)
                panel.open(echo)
                panel.open(PanelTab.Artifact("a"))
                panel.open(PanelTab.Browser(AgentId("echo"), SessionId("s")))
                val s = panel.state.value
                assertEquals(listOf(PanelTab.Browser(AgentId("echo"), SessionId("s")), PanelTab.Artifact("a")), s.tabs)
                assertEquals(SessionId("s"), (s.tabs[0] as PanelTab.Browser).sessionId)
                assertTrue(s.showing(echo))
            }
        }

        test("closing the shown tab shows its neighbour") {
            with(it) {
                val panel = SidePanelViewModel()
                listOf(PanelTab.AgentSettings, echo, PanelTab.Computer("mac")).forEach(panel::open)
                panel.select(echo)
                panel.close(echo)
                assertEquals(PanelTab.Computer("mac"), panel.state.value.selected)
                panel.close(PanelTab.Computer("mac"))
                assertEquals(PanelTab.AgentSettings, panel.state.value.selected)
            }
        }

        test("toggling the shown tab closes it and selecting it collapses") {
            with(it) {
                val panel = SidePanelViewModel()
                panel.toggle(echo)
                assertTrue(panel.state.value.showing(echo))
                panel.select(echo)
                assertTrue(panel.state.value.collapsed)
                panel.toggle(echo)
                assertTrue(panel.state.value.showing(echo))
                panel.toggle(echo)
                assertEquals(emptyList(), panel.state.value.tabs)
            }
        }

        test("dragging narrow collapses and keeps the width") {
            with(it) {
                val panel = SidePanelViewModel()
                panel.resize(900f, 700f)
                assertEquals(700f, panel.state.value.width)
                panel.resize(100f, 700f)
                assertTrue(panel.state.value.collapsed)
                assertEquals(700f, panel.state.value.width)
                panel.resize(300f, 700f)
                assertEquals(MinPanelWidth, panel.state.value.width)
                assertFalse(panel.state.value.collapsed)
            }
        }
    }
}
