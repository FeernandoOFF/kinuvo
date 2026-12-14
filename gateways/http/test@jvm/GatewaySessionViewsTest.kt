@file:RealTime

package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionListParams
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionPage
import kinuvo.protocol.session.SessionsParams
import kinuvo.testing.RealTime
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val GatewaySessionViewsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("an unbounded requested view stops at 200 Sessions and queries page beyond it") {
        gateway(start = { TestServer.start(scenario = {
            val many = agent("many")
            repeat(210) { session(many, "Chat $it") }
        }) }) {
            val transport = transport(server.pairDevice())
            val agent = AgentId("many")
            val view = transport.watch(SessionOperations.Sessions, SessionListParams(agent, Int.MAX_VALUE), SessionPage::apply)
            val connection = scope.async { transport.connect() }
            try {
                val page = within { view.state.first { it != null }!! }
                assertEquals(200, page.sessions.size)
                assertTrue(page.hasMore)
                val older = transport.call(SessionOperations.List, SessionsParams(agent, before = page.sessions.last().id, limit = Int.MAX_VALUE))
                assertEquals(10, older.sessions.size)
                assertFalse(older.hasMore)
                assertEquals(210, (page.sessions + older.sessions).distinctBy { it.id }.size)
            } finally { connection.cancelAndJoin(); transport.dispose() }
        }
    }

    test("large summaries and favorites connect resume and page within native SSE limits") {
        gateway(start = { TestServer.start(scenario = {
            val many = agent("many")
            repeat(210) { session(many, "Chat $it " + "界".repeat(30_000), favorite = true) }
        }) }) {
            val transport = transport(server.pairDevice())
            val agent = AgentId("many")
            val view = transport.watch(SessionOperations.Sessions, SessionListParams(agent, Int.MAX_VALUE), SessionPage::apply)
            var connection = scope.async { transport.connect() }
            try {
                val page = within { view.state.first { it != null }!! }
                val event = ViewEvent(view.id, "epoch", 0, payload = ProtocolJson.encodeToJsonElement(SessionPage.serializer(), page))
                assertTrue(ProtocolJson.encodeToString(ViewEvent.serializer(), event).encodeToByteArray().size < StreamEvents.MaxFrameBytes - 1024)
                assertTrue(page.sessions.isNotEmpty() && page.sessions.size < 200)
                assertTrue(page.hasMore)
                connection.cancelAndJoin()
                connection = scope.async { transport.connect() }
                within { transport.stream.first { it?.resumed == true } }
                val loaded = page.sessions.map { it.id }.toMutableSet()
                var before: SessionId? = page.sessions.last().id
                while (before != null) {
                    val older = transport.call(SessionOperations.List, SessionsParams(agent, before = before, limit = 200))
                    assertTrue(older.sessions.isNotEmpty())
                    loaded += older.sessions.map { it.id }
                    before = older.sessions.last().id.takeIf { older.hasMore }
                }
                assertEquals(210, loaded.size)
            } finally { connection.cancelAndJoin(); transport.dispose() }
        }
    }
}
