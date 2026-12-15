package kinuvo.ui.e2e

import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.screen.ScreenOperations
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.board.TaskOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import androidx.compose.ui.test.isEnabled
import kinuvo.testing.server.FakeBrowser
import kinuvo.testing.server.FakeBrowserPlugin
import kinuvo.testing.server.computer
import kinuvo.protocol.browser.BrowserTab
import kinuvo.protocol.computer.ComputerActionKind
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.agent.AgentId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

val SessionFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("pairing then opening an existing Session loads history and receives a reply") {
        appTest("session-after-pairing", scenario = { agent ->
            session(agent, "Saved chat") {
                user("Saved question")
                assistant("Saved answer")
            }
        }) {
            openPairing(pairingCode)
            tap("Agents and sessions")
            tap("Saved chat")
            await("Saved question")
            await("Saved answer")
            tap("Message")
            type("Continue saved chat")
            tap("Send")
            await(REPLY)
            requestsAtLeast(SessionOperations.Get)
            requestsAtLeast(SessionOperations.Subscribe)
            requests(SessionOperations.Create, 0)
            requests(ChatOperations.Send, 1)
        }
    }

    test("expired pairing code stays on the connect screen") {
        appTest("pairing-rejected") {
            openPairing("000000")
            await("Invalid or expired pairing code")
            await("Connect to a Server")
            gone("Start a Session with E2E Agent")
            assertScreenshot("rejected")
            requests(DeviceOperations.Tools, 0)
            requests(AgentOperations.List, 0)
        }
    }

    test("favorites and renames the open session") {
        appTest("session-details") {
            startChat()
            tap("More")
            gone("Settings")
            assertScreenshot("session-menu")
            tap("Add to favorites")
            tap("More")
            await("Remove from favorites")
            tap("Rename")
            await("Rename Session")
            clear()
            type("Trip plans")
            screenshot("rename")
            tap("Save")
            gone("Rename Session")
            tap("Agents and sessions")
            await("FAVORITES")
            assertScreenshot("favorites")
            tap("Trip plans")
            await(REPLY)
            requests(SessionOperations.Create, 1)
            requests(ChatOperations.Send, 1)
            requests(SessionOperations.Update, 2)
            assertEquals(listOf(true to null, null to "Trip plans"), server.spy.params(SessionOperations.Update).map { it.favorite to it.title })
        }
    }

    test("reply received elsewhere survives return and resume") {
        appTest("session-return",
            script = { on("From the laptop") { reply("Reply received while on Board") } },
            scenario = { task("Plan mobile tests") },
        ) {
            startChat()
            openHome()
            tap("Board")
            await("Plan mobile tests")
            val laptop = server.client("Laptop").also { it.connect() }
            val session = server.harness.store.sessions(AgentId("e2e")).single()
            laptop.call(ChatOperations.Send, SendParams(AgentId("e2e"), session.id, "From the laptop"))
            returnToChat()
            await("Hello from Maestro")
            await("Reply received while on Board")
            screenshot("returned")
            background()
            requestsAtLeast(DeviceOperations.Presence, 2)
            assertEquals(false, server.spy.params(DeviceOperations.Presence).last().active)
            foreground()
            await("Hello from Maestro")
            await(REPLY)
            await("Reply received while on Board")
            requests(SessionOperations.Create, 1)
            requestsAtLeast(TaskOperations.List)
            until("the app to be active again") { server.spy.params(DeviceOperations.Presence).last().active }
            assertTrue(server.spy.params(DeviceOperations.Presence).count { it.active } >= 2)
            assertEquals(1, server.spy.params(ChatOperations.Send).count { it.text == "Hello from Maestro" })
        }
    }

    test("computer live view take over and hand back") {
        appTest("computers") {
            pair()
            val pixel = server.computer("Pixel")
            openHome()
            tap("Computers")
            gone("Back")
            await("Watching")
            screenshot("computers")
            tap("Pixel")
            await("Watching")
            tap("Take over")
            await("In control")
            await(label("Recent apps").and(isEnabled()))
            screenshot("in-control")
            tap("Keys")
            screenshot("keys")
            tap("Android Home")
            tap("Hand back")
            await("Watching")
            requestsAtLeast(ScreenOperations.List)
            requestsAtLeast(ScreenOperations.Watch)
            requests(ScreenOperations.Control, 2)
            assertEquals(listOf(true, false), server.spy.params(ScreenOperations.Control).map { it.take })
            requests(ScreenOperations.Input, 1)
            assertTrue(pixel.requests.any { it.action?.kind == ComputerActionKind.Key && it.action?.key.equals("home", ignoreCase = true) })
        }
    }

    test("browser dock shows the live screen") {
        appTest("browser",
            plugins = listOf(FakeBrowserPlugin(FakeBrowser(listOf(BrowserTab("browser-tab", AgentId("e2e"), "Private site", "http://lab.internal"))))),
        ) {
            startChat()
            tap("Browser")
            await("Private site")
            await("Live screen")
            await("Take over")
            screenshot("browser")
            tap("Take over")
            await("In control")
            await("Tabs & address")
            screenshot("in-control")
            tap("Back")
            await(REPLY)
            requestsAtLeast(ScreenOperations.List)
            requestsAtLeast(ScreenOperations.Watch)
            requestsAtLeast(ScreenOperations.Ack)
            assertEquals(true, server.spy.params(ScreenOperations.Control).first().take)
        }
    }
}
