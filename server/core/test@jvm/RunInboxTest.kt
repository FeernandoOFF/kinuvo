package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.deleteTree
import kinuvo.server.execution.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionId
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private class RunInboxTestFixture {
    val home = Path(SystemTemporaryDirectory, "inbox-journal-${Uuid.random()}")
    val agent = AgentId("work")
    val session = SessionId("s-1")
    fun message(id: String) = InboxMessage(id, SendParams(agent, session, "text $id"), "User")
    fun cleanup() = deleteTree(home)
}

val RunInboxTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RunInboxTestFixture() } closeWith { cleanup() } asContextForEach {
        test("journals queued messages and owed Sub-agent results until they are delivered") {
            val journal = FileInboxJournal(home)
            val inbox = RunInbox<InboxMessage, String>(journal) { it }
            inbox.enqueue(agent, session, message("a"))
            inbox.enqueue(agent, session, message("b"))
            inbox.offerWake(agent, session, "wake")
            inbox.owe(agent, session, listOf("child:1", "child:2"))
            assertEquals(listOf(InboxRecord(agent, session, listOf(message("a"), message("b")), listOf("child:1", "child:2"))), FileInboxJournal(home).load())
            assertEquals(message("a"), inbox.take(session))
            assertTrue(inbox.cancel(session) { it.id == "b" })
            assertEquals("wake", inbox.takeWake(session))
            inbox.delivered(session, listOf("child:1"))
            assertEquals(listOf(InboxRecord(agent, session, children = listOf("child:2"))), journal.load())
            inbox.delivered(session, listOf("child:2"))
            assertEquals(emptyList(), journal.load())
        }

        test("a paused inbox keeps its queue, and forgetting it deletes its journal") {
            val journal = FileInboxJournal(home)
            val inbox = RunInbox<InboxMessage, String>(journal) { it }
            inbox.enqueue(agent, session, message("a"))
            inbox.pause(null, session)
            assertNull(inbox.take(session))
            inbox.resume(session)
            inbox.requeue(agent, session, listOf(message("z")))
            assertEquals(listOf("z", "a"), journal.load().single().queued.map { it.id })
            inbox.forget(agent, session)
            assertEquals(emptyList(), journal.load())
        }
    }
}
