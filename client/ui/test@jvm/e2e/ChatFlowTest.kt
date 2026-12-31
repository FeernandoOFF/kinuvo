@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package kinuvo.ui.e2e

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.agent.AgentOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.protocol.session.SendParams
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class ChatFlowTestFixture {
    val held = CompletableDeferred<Unit>()
}

val ChatFlowTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ChatFlowTestFixture() } asContextForEach {
        test("pairs starts a session and shows the reply") {
            with(it) {
                appTest("chat", script = { on("Hello from Maestro") { reply(REPLY, after = held) } }) {
                    screenshot("pairing")
                    pair()
                    screenshot("new-session")
                    tap("Message")
                    type("Hello from Maestro")
                    tap("Send")
                    await("Working…")
                    held.complete(Unit)
                    await(REPLY)
                    gone("Working…")
                    settle(1500)
                    screenshot("reply")
                    fun bounds(text: String) = ui.onAllNodes(label(text), useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }
                    // The title and the drawer's Session row name it too; the bubble is the one against the right edge.
                    assertTrue(bounds("Hello from Maestro").maxBy { it.right }.bottom <= bounds(REPLY).single().top, "the reply shows below the message")
                    requestsAtLeast(DeviceOperations.Tools)
                    requestsAtLeast(AgentOperations.List)
                    requests(SessionOperations.Create, 1)
                    requests(ChatOperations.Send, 1)
                    assertEquals(listOf("Hello from Maestro"), server.spy.params(ChatOperations.Send).map(SendParams::text))
                }
            }
        }


        test("second send in an open session shows its own reply") {
            with(it) {
                appTest("chat-second-send",
                    script = { on("Hey") { reply("Hi there") }; on("Who are you") { reply("I'm the E2E Agent", after = held) } },
                ) {
                    pair()
                    tap("Message")
                    type("Hey")
                    tap("Send")
                    await("Hi there")
                    settle(500)
                    tap("Message")
                    type("Who are you")
                    tap("Send")
                    await("Working…")
                    held.complete(Unit)
                    await("I'm the E2E Agent")
                    gone("Working…")
                    settle(500)
                    screenshot("second-reply")
                    requests(ChatOperations.Send, 2)
                    assertEquals(listOf("Hey", "Who are you"), server.spy.params(ChatOperations.Send).map(SendParams::text))
                }
            }
        }
    }

    test("quick chat asks before its first message reaches a provider") {
        appTest("quick-chat-consent", aiConsent = true) {
            pair()
            tap("Agents and sessions")
            tap("Message…")
            type("Hello from quick chat")
            tap("Send. Long press.*")
            await("Send your messages to .*")
            screenshot("consent")
            requests(ChatOperations.Send, 0)
            tap("Allow")
            await(REPLY)
            requests(ChatOperations.Send, 1)
        }
    }
}
