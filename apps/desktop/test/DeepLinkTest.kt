package kinuvo.desktop

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.openLink
import kinuvo.app.connection.pendingLink
import kinuvo.app.connection.pendingPairLink
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.device.Links
import kinuvo.protocol.session.SessionId
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private class DeepLinkTestFixture {
     fun reset() {
        pendingLink.value = null
        pendingPairLink.value = null
    }
}

val DeepLinkTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DeepLinkTestFixture() } closeWith { reset() } asContextForEach {
        test("pair link shows the window then is pending") {
            with(it) {
                var shown = 0
                val link = Links.pair("http://192.168.1.5:7878", "ABCD1234")
                forwardDeepLink(URI(link), { shown++ }, ::openLink)
                assertEquals(1, shown)
                assertNotNull(pendingPairLink.value)
            }
        }

        test("chat link opens that session") {
            with(it) {
                val link = Links.chat(AgentId("kai"), SessionId("s1"))
                forwardDeepLink(URI(link), {}, ::openLink)
                val route = pendingLink.value
                assertEquals(AgentId("kai"), route?.agentId)
                assertEquals(SessionId("s1"), route?.sessionId)
            }
        }

        test("unknown link only shows the window") {
            with(it) {
                var shown = 0
                forwardDeepLink(URI("kinuvo://unknown?x=1"), { shown++ }, ::openLink)
                assertEquals(1, shown)
                assertNull(pendingLink.value)
                assertNull(pendingPairLink.value)
            }
        }
    }
}
