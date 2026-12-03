package kinuvo.desktop

import kinuvo.app.connection.openLink
import kinuvo.app.connection.pendingLink
import kinuvo.app.connection.pendingPairLink
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.device.Links
import kinuvo.protocol.session.SessionId
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DeepLinkTest {
    @AfterTest fun reset() {
        pendingLink.value = null
        pendingPairLink.value = null
    }

    @Test fun pairLinkShowsTheWindowThenIsPending() {
        var shown = 0
        val link = Links.pair("http://192.168.1.5:7878", "ABCD1234")
        forwardDeepLink(URI(link), { shown++ }, ::openLink)
        assertEquals(1, shown)
        assertNotNull(pendingPairLink.value)
    }

    @Test fun chatLinkOpensThatSession() {
        val link = Links.chat(AgentId("kai"), SessionId("s1"))
        forwardDeepLink(URI(link), {}, ::openLink)
        val route = pendingLink.value
        assertEquals(AgentId("kai"), route?.agentId)
        assertEquals(SessionId("s1"), route?.sessionId)
    }

    @Test fun unknownLinkOnlyShowsTheWindow() {
        var shown = 0
        forwardDeepLink(URI("kinuvo://unknown?x=1"), { shown++ }, ::openLink)
        assertEquals(1, shown)
        assertNull(pendingLink.value)
        assertNull(pendingPairLink.value)
    }
}
