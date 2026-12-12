package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.deleteTree
import kinuvo.server.execution.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.QueuedMessage
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SUB_AGENT_TAKEN
import kinuvo.protocol.session.SubAgentState
import kinuvo.protocol.session.SubAgentStatus
import kinuvo.protocol.session.ToolCallId
import kinuvo.protocol.session.SessionId
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

private class RunInboxTestFixture {
    val home = Path(SystemTemporaryDirectory, "inbox-journal-${Uuid.random()}")
    val agent = AgentId("work")
    val session = SessionId("s-1")
    fun message(id: String) = InboxMessage(id, SendParams(agent, session, "text $id"), "User")
    fun queued(id: String) = Queued(message(id), QueuedMessage(id, "text $id"), Unit)
    fun cleanup() = deleteTree(home)
}

val RunInboxTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RunInboxTestFixture() } closeWith { cleanup() } asContextForEach {
        test("journals queued messages and owed Sub-agent results until they are delivered", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val database = inMemoryDatabase(home)
                    val journal = RoomInboxJournal(database)
                    val inbox = RunInbox<Unit, String>(journal)
                    inbox.enqueue(agent, session, queued("a"))
                    inbox.enqueue(agent, session, queued("b"))
                    inbox.offerWake(agent, session, "wake")
                    inbox.owe(agent, session, listOf("child:1", "child:2"))
                    assertEquals(listOf(InboxRecord(agent, session, listOf(message("a"), message("b")), listOf("child:1", "child:2"))), RoomInboxJournal(database).load())
                    assertEquals("a", inbox.take(session)?.message?.id)
                    assertEquals(listOf(message("a").copy(claimed = true), message("b")), journal.load().single().queued)
                    assertTrue(inbox.cancel(session, "b"))
                    inbox.ack(session, "a")
                    assertEquals("wake", inbox.takeWake(session))
                    inbox.delivered(session, listOf("child:1"))
                    assertEquals(listOf(InboxRecord(agent, session, children = listOf("child:2"))), journal.load())
                    inbox.delivered(session, listOf("child:2"))
                    assertEquals(emptyList(), journal.load())
                }
            }
        }

        test("a claim cut off by a crash is delivered once: requeued unless its run logged it", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val database = inMemoryDatabase(home)
                    val journal = RoomInboxJournal(database)
                    val started = RunInbox<Unit, String>(journal)
                    started.enqueue(agent, session, queued("a"))
                    started.enqueue(agent, session, queued("b"))
                    started.enqueue(agent, session, queued("c"))
                    started.take(session)

                    val lost = RunInbox<Unit, String>(journal)
                    lost.restore(journal.load().single())
                    lost.reconcile(session, listOf(SessionEntry.RunStarted("a", "user", "kinuvo")))
                    assertEquals(listOf("a", "b", "c"), lost.queued(session).map { it.message.id })
                    assertEquals(listOf(message("a"), message("b"), message("c")), journal.load().single().queued)

                    assertEquals("a", lost.take(session)?.message?.id)
                    val native = RunInbox<Unit, String>(journal)
                    native.restore(journal.load().single())
                    native.reconcile(session, listOf(SessionEntry.RunStarted("a", "user", "kinuvo"), SessionEntry.UserMessage("text a"), SessionEntry.RunEnded("a", RunEndOutcome.Failed("interrupted"))))
                    assertEquals(listOf("b", "c"), native.queued(session).map { it.message.id })

                    assertEquals("b", native.take(session)?.message?.id)
                    val external = RunInbox<Unit, String>(journal)
                    external.restore(journal.load().single())
                    external.reconcile(session, listOf(SessionEntry.UserMessage("text b", submissionId = "b")))
                    assertEquals(listOf(message("c")), journal.load().single().queued)
                }
            }
        }

        test("a Stop's pause survives a restart, and restoring writes nothing", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val database = inMemoryDatabase(home)
                    val journal = RoomInboxJournal(database)
                    val inbox = RunInbox<Unit, String>(journal)
                    inbox.enqueue(agent, session, queued("a"))
                    inbox.pause(null, session, durable = true)
                    val record = journal.load().single()
                    assertTrue(record.stopped)
                    journal.delete(agent, session)
                    val restored = RunInbox<Unit, String>(journal)
                    restored.restore(record)
                    assertEquals(emptyList(), journal.load())
                    assertTrue(restored.paused(session))
                    assertNull(restored.take(session))
                    restored.resume(session)
                    assertEquals(listOf(record.copy(stopped = false)), journal.load())
                }
            }
        }

        test("a failed journal write changes nothing, so a take stays queued and an enqueue can be sent again", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var failing = false
                    val database = inMemoryDatabase(home)
                    val journal = object : InboxJournal {
                        val inner = RoomInboxJournal(database)
                        override suspend fun load() = inner.load()
                        override suspend fun save(record: InboxRecord) { check(!failing) { "Disk full" }; inner.save(record) }
                        override suspend fun delete(agentId: AgentId, sessionId: SessionId) { check(!failing) { "Disk full" }; inner.delete(agentId, sessionId) }
                    }
                    val inbox = RunInbox<Unit, String>(journal)
                    inbox.enqueue(agent, session, queued("a"))
                    failing = true
                    assertFailsWith<IllegalStateException> { inbox.take(session) }
                    assertEquals(listOf("a"), inbox.queued(session).map { it.message.id })
                    assertEquals(emptyList(), inbox.claims(session))
                    assertFailsWith<IllegalStateException> { inbox.enqueue(agent, session, queued("b")) }
                    assertEquals(listOf("a"), inbox.queued(session).map { it.message.id })
                    failing = false
                    assertEquals("a", inbox.take(session)?.message?.id)
                    assertEquals(listOf(message("a").copy(claimed = true)), journal.load().single().queued)
                }
            }
        }

        test("a claim whose failure was logged is settled at boot, not delivered again", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val journal = RoomInboxJournal(inMemoryDatabase(home))
                    val inbox = RunInbox<Unit, String>(journal)
                    inbox.restore(InboxRecord(agent, session, listOf(message("failed").copy(claimed = true), message("next"))))
                    inbox.reconcile(session, listOf(SessionEntry.Notice("queued-failed:failed", "queued_message_failed", "Broken")))
                    assertEquals(listOf("next"), inbox.queued(session).map { it.message.id })
                    assertEquals(emptyList(), inbox.claims(session))
                }
            }
        }

        test("a quarantined restored inbox delivers nothing and leaves its sidecar alone", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val journal = RoomInboxJournal(inMemoryDatabase(home))
                    val record = InboxRecord(agent, session, listOf(message("stored")), listOf("child:1"))
                    journal.save(record)
                    val inbox = RunInbox<Unit, String>(journal)
                    inbox.restore(record)
                    inbox.quarantine(session)
                    assertNull(inbox.take(session))
                    assertEquals(emptyList(), inbox.queued(session))
                    inbox.resume(session)
                    inbox.delivered(session, listOf("child:1"))
                    assertEquals(listOf(record), journal.load())
                }
            }
        }

        test("a result an agents_wait returned is settled at boot, not woken for again", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val inbox = RunInbox<Unit, String>(RoomInboxJournal(inMemoryDatabase(home)))
                    inbox.restore(InboxRecord(agent, session, children = listOf("child:turn")))
                    val taken = SubAgentState(SessionId("child"), agent, ToolCallId("call"), "work", SubAgentStatus.Completed, turnId = "turn")
                    inbox.reconcile(session, listOf(SessionEntry.Notice("taken", SUB_AGENT_TAKEN, "", child = taken)))
                    assertEquals(emptySet(), inbox.owed(session))
                }
            }
        }

        test("a quarantined Session still wakes and owes in memory, without touching its sidecar", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val journal = RoomInboxJournal(inMemoryDatabase(home))
                    val record = InboxRecord(agent, session, listOf(message("stored")))
                    journal.save(record)
                    val inbox = RunInbox<Unit, String>(journal)
                    inbox.restore(record)
                    inbox.quarantine(session)
                    inbox.offerWake(agent, session, "wake")
                    inbox.owe(agent, session, listOf("child:1"))
                    inbox.openSteering(agent, session)
                    assertTrue(inbox.steer(session, Unit))
                    assertEquals(listOf(Unit), inbox.drainSteering(session))
                    assertEquals("wake", inbox.takeWake(session))
                    assertEquals(setOf("child:1"), inbox.owed(session))
                    assertNull(inbox.take(session))
                    assertEquals(listOf(record), journal.load())
                }
            }
        }

        test("a quarantined Session keeps its sidecar and refuses new queued messages", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val journal = RoomInboxJournal(inMemoryDatabase(home))
                    journal.save(InboxRecord(agent, session, listOf(message("old"))))
                    val inbox = RunInbox<Unit, String>(journal)
                    inbox.quarantine(session)
                    assertFailsWith<IllegalStateException> { inbox.enqueue(agent, session, queued("new")) }
                    inbox.owe(agent, session, listOf("child:1"))
                    assertEquals(listOf(InboxRecord(agent, session, listOf(message("old")))), journal.load())
                }
            }
        }

        test("a paused inbox keeps its queue, and forgetting it deletes its journal for good", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val journal = RoomInboxJournal(inMemoryDatabase(home))
                    val inbox = RunInbox<Unit, String>(journal)
                    inbox.pause(null, SessionId("empty"), durable = true)
                    inbox.enqueue(agent, session, queued("a"))
                    inbox.pause(null, session)
                    assertNull(inbox.take(session))
                    inbox.resume(session)
                    inbox.requeue(agent, session, listOf(queued("z")))
                    assertEquals(listOf("z", "a"), journal.load().single().queued.map { it.id })
                    inbox.forget(agent, session)
                    inbox.owe(agent, session, listOf("child:1"))
                    inbox.requeue(agent, session, listOf(queued("y")))
                    assertEquals(emptyList(), journal.load())
                }
            }
        }

        test("vetoed attempts slow delivery down but never warn the Session; a real failure does, once") {
            val backoff = Backoff(DeliveryRetry(first = 1, cap = 4, slow = 100, failures = 2))
            assertEquals(listOf(false, false, false, false), List(4) { backoff.failed(veto = true) })
            assertEquals(100, backoff.delay)
            assertTrue(backoff.failed(veto = false))
            assertFalse(backoff.failed(veto = false))
            assertTrue(backoff.reset())
            assertEquals(0, backoff.delay)
        }
    }
}
