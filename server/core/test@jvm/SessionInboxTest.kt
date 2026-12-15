package kinuvo.server

import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.device.DeviceOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.capability.ServerFeature
import kinuvo.protocol.connection.PresenceParams
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SubscribeParams
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.session.SessionParams
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.session.SessionsParams
import kinuvo.protocol.session.UpdateSessionParams
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class SessionInboxTestFixture {
    fun replyWhileViewing(sameSession: Boolean) = runBlocking {
        val agent = AgentId("inbox")
        TestServer.start(script = { reply("Finished") }, scenario = { agent("inbox") }).use { server ->
            withTimeout(15_000) {
                val desktop = server.client("desktop", server.pairDevice("desktop")).also { it.connect() }
                val id = desktop.call(SessionOperations.Create, AgentRef(agent)).id
                desktop.call(SessionOperations.Subscribe, SubscribeParams(agent, id))
                val viewed = if (sameSession) id else desktop.call(SessionOperations.Create, AgentRef(agent)).id
                desktop.call(DeviceOperations.Presence, PresenceParams(active = true, viewing = viewed))
                val finished = async(start = CoroutineStart.UNDISPATCHED) {
                    desktop.events(SessionOperations.Updates).first { it.sessionId == id && (it.change as? SessionChange.Run)?.event is AgUiEvent.RunFinished }
                }
                desktop.call(ChatOperations.Send, SendParams(agent, id, "Start"))
                finished.await()
                if (sameSession) assertFalse(desktop.call(SessionOperations.Get, SessionParams(agent, id)).unread)
                else assertTrue(desktop.call(SessionOperations.Get, SessionParams(agent, id)).unread)
            }
        }
    }
}

val SessionInboxTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SessionInboxTestFixture() } asContextForEach {
        test("inbox changes reach another device") {
            with(it) {
                val agent = AgentId("inbox")
                TestServer.start(script = { reply("Finished") }, scenario = { agent("inbox") }).use { server ->
                    withTimeout(15_000) {
                        val phone = server.client("phone", server.pairDevice("phone")).also { it.connect() }
                        val desktop = server.client("desktop", server.pairDevice("desktop")).also { it.connect() }
                        assertTrue(ServerFeature.SessionInbox in requireNotNull(phone.lastConnect).capabilities.features)
                        val id = desktop.call(SessionOperations.Create, AgentRef(agent)).id
                        desktop.call(SessionOperations.Subscribe, SubscribeParams(agent, id))
                        val changes = phone.events(SessionOperations.SessionChanged)

                        val settled = async(start = CoroutineStart.UNDISPATCHED) { changes.first { it.id == id && it.settled } }
                        desktop.call(SessionOperations.Update, UpdateSessionParams(agent, id, settled = true))
                        settled.await()
                        assertTrue(phone.call(SessionOperations.List, SessionsParams(agent)).sessions.single().settled)

                        val started = async(start = CoroutineStart.UNDISPATCHED) { changes.first { it.id == id && it.status == SessionStatus.Running } }
                        val unread = async(start = CoroutineStart.UNDISPATCHED) { changes.first { it.id == id && it.unread } }
                        desktop.call(ChatOperations.Send, SendParams(agent, id, "Start"))
                        assertFalse(started.await().settled)
                        assertTrue(unread.await().unread)
                        assertTrue(phone.call(SessionOperations.List, SessionsParams(agent)).sessions.single().unread)

                        val read = async(start = CoroutineStart.UNDISPATCHED) {
                            desktop.events(SessionOperations.SessionChanged).first { it.id == id && !it.unread }
                        }
                        phone.call(SessionOperations.Update, UpdateSessionParams(agent, id, seen = true))
                        assertFalse(read.await().unread)
                        assertFalse(desktop.call(SessionOperations.List, SessionsParams(agent)).sessions.single().unread)
                    }
                }
            }
        }

        test("a reply watched in the foreground is read") {
            with(it) {
                replyWhileViewing(sameSession = true)
            }
        }

        test("a reply in a cached session is unread") {
            with(it) {
                replyWhileViewing(sameSession = false)
            }
        }
    }
}
