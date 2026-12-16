// Real Server threads and restartable homes exercise admission and recovery.
@file:RealTime

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import kotlinx.serialization.json.JsonElement
import kinuvo.protocol.session.*
import kinuvo.server.execution.SubmissionReceipts
import kinuvo.server.execution.RoomInboxJournal
import kinuvo.server.execution.RunInbox
import kinuvo.server.execution.RoomExecutionRecoveryStore
import kinuvo.server.execution.InboxMessage
import kinuvo.server.execution.Queued
import kinuvo.server.storage.SubmissionConsumption
import kinuvo.server.storage.SubmissionOutcome
import kinuvo.server.storage.SUBMISSION_RECEIPT_LIMIT
import kinuvo.server.storage.SUBMISSION_RECEIPT_RETENTION_MILLIS
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.testing.RealTime
import kinuvo.testing.server.FakeHarness
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import java.nio.file.Files
import kotlin.io.path.deleteRecursively
import kotlin.io.path.ExperimentalPathApi
import kotlin.test.*

private val receiptAgent = AgentId("work")

private suspend fun TestServer.submit(params: SendParams): Outcome<JsonElement> =
    runtime.operations.invoke(ChatOperations.Send.name, ProtocolJson.encodeToJsonElement(ChatOperations.Send.params, params), Credential(auth.sessionToken()))

private suspend fun TestServer.sendReceipt(params: SendParams): SendResult =
    ProtocolJson.decodeFromJsonElement(ChatOperations.Send.result, assertIs<Outcome.Ok<JsonElement>>(submit(params)).value)

val SubmissionReceiptsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("an external duplicate keeps its admission and changed input conflicts before queueing") {
        val hold = CompletableDeferred<Unit>()
        val fake = FakeHarness { hold.await(); reply("done") }
        TestServer.start(harnesses = listOf(fake), scenario = { externalAgent(fake, "work") }).use { server ->
            val session = server.startSession(receiptAgent).id
            val params = SendParams(receiptAgent, session, "hello", submissionId = "same", delivery = SendDelivery.QueueIfBusy)
            val original = server.sendReceipt(params)
            assertFalse(original.queued)
            assertEquals(original, server.sendReceipt(params))
            assertEquals(WireErrorCode.Conflict, assertIs<Outcome.Failed>(server.submit(params.copy(text = "different"))).error.code)
            val queued = params.copy(submissionId = "queued")
            val receipt = server.sendReceipt(queued)
            assertTrue(receipt.queued)
            assertEquals(receipt, server.sendReceipt(queued))
            assertEquals(WireErrorCode.Conflict, assertIs<Outcome.Failed>(server.submit(queued.copy(text = "different"))).error.code)
            hold.complete(Unit)
        }
    }

    test("a consumed queued receipt survives restart and transcript truncation") {
        val home = Path(Files.createTempDirectory("kinuvo-receipt-restart").toString())
        val first = TestServer.start(home = home, script = { on("hello") { reply("done") } }, scenario = { agent("work") })
        val session = first.startSession(receiptAgent).id
        val finished = CompletableDeferred<Unit>()
        first.harness.log.onEvent { _, id, event -> if (id == session && event is AgentEvent.RunFinished) finished.complete(Unit) }
        val params = SendParams(receiptAgent, session, "hello", submissionId = "queued", delivery = SendDelivery.Queue)
        val original = first.sendReceipt(params)
        assertTrue(original.queued)
        withTimeout(5_000) { finished.await() }
        first.stop()
        val second = TestServer.start(home = home)
        assertEquals(original, second.sendReceipt(params))
        second.harness.log.truncate(receiptAgent, session, 0)
        second.stop()
        TestServer.start(home = home).use { third ->
            val before = third.harness.store.entries(receiptAgent, session)
            assertEquals(original, third.sendReceipt(params))
            assertEquals(before, third.harness.store.entries(receiptAgent, session))
        }
    }

    for (external in listOf(false, true)) for (queue in listOf(false, true)) {
        test("a disk crash between ${if (queue) "queue" else "start"} admission and receipt rolls back for ${if (external) "external" else "built in"} runs") {
            val directory = Files.createTempDirectory("kinuvo-receipt-crash")
            val home = Path(directory.toString())
            val fake = FakeHarness { reply("done") }
            try {
                val first = TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                    scenario = { if (external) externalAgent(fake, "work") else agent("work") })
                val session = first.startSession(receiptAgent).id
                val params = SendParams(receiptAgent, session, "hello", submissionId = "crash", delivery = if (queue) SendDelivery.Queue else SendDelivery.QueueIfBusy)
                var reachedWrite = false
                first.harness.submissionReceipts.admissionWritten = { reachedWrite = true; throw RuntimeException("simulated crash before receipt") }
                try {
                    val failure = assertIs<Outcome.Failed>(first.submit(params))
                    assertEquals(WireErrorCode.Internal, failure.error.code)
                    assertTrue(reachedWrite)
                    assertNull(first.harness.database!!.submissions.get(session.value, "crash", System.currentTimeMillis()))
                } finally {
                    first.harness.submissionReceipts.admissionWritten = {}
                    first.stop()
                }
                TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                    scenario = { if (external) externalAgent(fake, "work") }, script = { on("hello") { reply("done") } }).use { restarted ->
                    assertTrue(restarted.harness.store.entries(receiptAgent, session).filterIsInstance<SessionEntry.UserMessage>().none { it.submissionId == "crash" })
                    if (external) assertIs<Outcome.Ok<JsonElement>>(restarted.runtime.operations.invoke(ExecutionOperations.Resume.name,
                        ProtocolJson.encodeToJsonElement(ExecutionRef.serializer(), ExecutionRef(session.value)), Credential(restarted.auth.sessionToken())))
                    val completed = CompletableDeferred<Unit>()
                    restarted.harness.log.onEvent { _, id, event -> if (id == session && event is AgentEvent.RunFinished) completed.complete(Unit) }
                    val result = restarted.sendReceipt(params)
                    assertEquals(queue, result.queued)
                    assertEquals(result, restarted.sendReceipt(params))
                    assertNotNull(restarted.harness.database!!.submissions.get(session.value, "crash", System.currentTimeMillis()))
                    withTimeout(5_000) { completed.await() }
                    assertEquals(1, restarted.harness.store.entries(receiptAgent, session).filterIsInstance<SessionEntry.UserMessage>().count { it.submissionId == "crash" })
                }
                TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                    scenario = { if (external) externalAgent(fake, "work") }).use { restarted ->
                    assertEquals(queue, restarted.sendReceipt(params).queued)
                    assertEquals(1, restarted.harness.store.entries(receiptAgent, session).filterIsInstance<SessionEntry.UserMessage>().count { it.submissionId == "crash" })
                }
            } finally {
                @OptIn(ExperimentalPathApi::class) directory.deleteRecursively()
            }
        }
    }

    for (external in listOf(false, true)) {
        test("two queued ${if (external) "external" else "native"} submissions keep their consumption links across disk restart") {
            val directory = Files.createTempDirectory("kinuvo-consumption-restart")
            val home = Path(directory.toString())
            val hold = CompletableDeferred<Unit>()
            val fake = FakeHarness { text -> if (text == "hold") hold.await(); reply("done") }
            val first = TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                script = { on("hold") { reply("done", after = hold) }; on("hello") { reply("done") } },
                scenario = { if (external) externalAgent(fake, "work") else agent("work") })
            try {
                val session = first.startSession(receiptAgent).id
                first.sendReceipt(SendParams(receiptAgent, session, "hold", submissionId = "active"))
                val params = listOf("one", "two").map { SendParams(receiptAgent, session, "hello", submissionId = it, delivery = SendDelivery.QueueIfBusy) }
                val admissions = params.map { input -> coroutineScope { List(8) { async { first.sendReceipt(input) } }.awaitAll().also { results ->
                    assertEquals(1, results.distinct().size)
                }.first() } }
                assertTrue(admissions.all { it.queued })
                val finished = Channel<Unit>(Channel.UNLIMITED)
                first.harness.log.onEvent { _, id, event -> if (id == session && event is AgentEvent.RunFinished) finished.trySend(Unit) }
                hold.complete(Unit)
                withTimeout(5_000) { repeat(3) { finished.receive() } }
                val database = requireNotNull(first.harness.database)
                val links = params.map { assertNotNull(database.submissions.get(session.value, requireNotNull(it.submissionId), System.currentTimeMillis())?.consumption) }
                assertEquals(2, links.map { it.runId }.distinct().size)
                assertTrue(links.all { it.outcome == SubmissionOutcome.Consumed && !it.attemptId.isNullOrBlank() })
                assertTrue(RoomInboxJournal(database).load().isEmpty())
                val entries = first.harness.store.entries(receiptAgent, session)
                for ((index, input) in params.withIndex()) {
                    val positions = database.sessions.range(session, 0, entries.size, 200).entries
                    assertEquals(links[index].runId, positions.single { (it.entry as? SessionEntry.UserMessage)?.submissionId == input.submissionId }.runId)
                }
                first.stop()
                TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                    scenario = { if (external) externalAgent(fake, "work") }).use { restarted ->
                    val beforeReplay = restarted.harness.store.entries(receiptAgent, session)
                    for ((index, input) in params.withIndex()) {
                        assertEquals(admissions[index], restarted.sendReceipt(input))
                        assertEquals(links[index], restarted.harness.database!!.submissions.get(session.value, requireNotNull(input.submissionId), System.currentTimeMillis())?.consumption)
                        assertEquals(WireErrorCode.Conflict, assertIs<Outcome.Failed>(restarted.submit(input.copy(text = "changed"))).error.code)
                    }
                    assertEquals(beforeReplay, restarted.harness.store.entries(receiptAgent, session))
                }
            } finally {
                hold.complete(Unit)
                first.stop()
                @OptIn(ExperimentalPathApi::class) directory.deleteRecursively()
            }
        }

        test("a ${if (external) "external" else "native"} queue restored from disk links the run that actually consumes it") {
            val directory = Files.createTempDirectory("kinuvo-consumption-restored")
            val home = Path(directory.toString())
            val fake = FakeHarness { reply("done") }
            val first = TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                scenario = { if (external) externalAgent(fake, "work") else agent("work") })
            try {
                val session = first.startSession(receiptAgent).id
                assertIs<Outcome.Ok<JsonElement>>(first.runtime.operations.invoke(ChatOperations.Stop.name,
                    ProtocolJson.encodeToJsonElement(StopParams.serializer(), StopParams(session)), Credential(first.auth.sessionToken())))
                val params = SendParams(receiptAgent, session, "hello", submissionId = "restored", delivery = SendDelivery.Queue)
                val original = first.sendReceipt(params)
                assertNull(first.harness.database!!.submissions.get(session.value, "restored", System.currentTimeMillis())?.consumption)
                first.stop()
                TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                    scenario = { if (external) externalAgent(fake, "work") }, script = { reply("done") }).use { restarted ->
                    assertEquals(original, restarted.sendReceipt(params))
                    if (external) assertIs<Outcome.Ok<JsonElement>>(restarted.runtime.operations.invoke(ExecutionOperations.Resume.name,
                        ProtocolJson.encodeToJsonElement(ExecutionRef.serializer(), ExecutionRef(session.value)), Credential(restarted.auth.sessionToken())))
                    val completed = Channel<Unit>(Channel.UNLIMITED)
                    restarted.harness.log.onEvent { _, id, event -> if (id == session && event is AgentEvent.RunFinished) completed.trySend(Unit) }
                    restarted.sendReceipt(SendParams(receiptAgent, session, "resume"))
                    withTimeout(5_000) { repeat(2) { completed.receive() } }
                    val consumption = assertNotNull(restarted.harness.database!!.submissions.get(session.value, "restored", System.currentTimeMillis())?.consumption)
                    assertEquals(SubmissionOutcome.Consumed, consumption.outcome)
                    if (!external) assertNotEquals(original.runId.value, consumption.runId)
                    assertNotNull(consumption.attemptId)
                    assertEquals(original, restarted.sendReceipt(params))
                    assertTrue(RoomInboxJournal(restarted.harness.database!!).load().isEmpty())
                }
            } finally {
                first.stop()
                @OptIn(ExperimentalPathApi::class) directory.deleteRecursively()
            }
        }

        test("a ${if (external) "external" else "native"} restored queue with a missing attachment records failure before removal") {
            val directory = Files.createTempDirectory("kinuvo-consumption-failure")
            val home = Path(directory.toString())
            val fake = FakeHarness { reply("done") }
            val server = TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                scenario = { if (external) externalAgent(fake, "work") else agent("work") })
            try {
                val session = server.startSession(receiptAgent).id
                val params = SendParams(receiptAgent, session, "input", submissionId = "missing", delivery = SendDelivery.Queue)
                val original = SendResult(session, RunId("missing"), "input", queued = true)
                val database = requireNotNull(server.harness.database)
                val inbox = RunInbox<Unit, Unit>(RoomInboxJournal(database))
                inbox.enqueue(receiptAgent, session, Queued(InboxMessage("missing", params.copy(attachments = listOf("removed-file")), "User"), QueuedMessage("missing", "input"), Unit)) { write ->
                    server.harness.submissionReceipts.admit(database, params, original, write)
                }
                inbox.pause(receiptAgent, session, durable = true)
                server.stop()
                TestServer.start(home = home, diskDatabase = true, harnesses = if (external) listOf(fake) else emptyList(),
                    scenario = { if (external) externalAgent(fake, "work") }, script = { reply("done") }).use { restarted ->
                    if (external) assertIs<Outcome.Ok<JsonElement>>(restarted.runtime.operations.invoke(ExecutionOperations.Resume.name,
                        ProtocolJson.encodeToJsonElement(ExecutionRef.serializer(), ExecutionRef(session.value)), Credential(restarted.auth.sessionToken())))
                    val failed = CompletableDeferred<Unit>()
                    restarted.harness.log.onEvent { _, id, event -> if (id == session && event is AgentEvent.RunError && event.runId.value == "missing") failed.complete(Unit) }
                    restarted.sendReceipt(SendParams(receiptAgent, session, "resume"))
                    withTimeout(5_000) { failed.await() }
                    val result = assertNotNull(restarted.harness.database!!.submissions.get(session.value, "missing", System.currentTimeMillis())?.consumption)
                    assertEquals(SubmissionOutcome.Failed, result.outcome)
                    assertNull(result.runId)
                    assertNotNull(result.reason)
                    assertTrue(RoomInboxJournal(restarted.harness.database!!).load().isEmpty())
                    assertTrue(restarted.harness.log.entries(receiptAgent, session).any { it is SessionEntry.Notice && it.id == "queued-failed:missing" })
                    assertEquals(original, restarted.sendReceipt(params))
                }
            } finally {
                server.stop()
                @OptIn(ExperimentalPathApi::class) directory.deleteRecursively()
            }
        }

        test("cancelling a queued ${if (external) "external" else "native"} submission persists its outcome and original receipt") {
            val hold = CompletableDeferred<Unit>()
            val fake = FakeHarness { hold.await(); reply("done") }
            TestServer.start(harnesses = if (external) listOf(fake) else emptyList(), script = { on("hold") { reply("done", after = hold) } },
                scenario = { if (external) externalAgent(fake, "work") else agent("work") }).use { server ->
                try {
                    val session = server.startSession(receiptAgent).id
                    server.sendReceipt(SendParams(receiptAgent, session, "hold"))
                    val params = SendParams(receiptAgent, session, "later", submissionId = "cancel", delivery = SendDelivery.QueueIfBusy)
                    val receipt = server.sendReceipt(params)
                    assertTrue(receipt.queued)
                    assertIs<Outcome.Ok<JsonElement>>(server.runtime.operations.invoke(ChatOperations.CancelQueued.name,
                        ProtocolJson.encodeToJsonElement(CancelQueuedParams.serializer(), CancelQueuedParams(receiptAgent, session, receipt.runId.value)), Credential(server.auth.sessionToken())))
                    val consumed = assertNotNull(server.harness.database!!.submissions.get(session.value, "cancel", System.currentTimeMillis())?.consumption)
                    assertEquals(SubmissionOutcome.Cancelled, consumed.outcome)
                    assertNull(consumed.runId)
                    assertEquals(receipt, server.sendReceipt(params))
                    assertTrue(RoomInboxJournal(server.harness.database!!).load().isEmpty())
                } finally { hold.complete(Unit) }
            }
        }
    }

    test("external recovery materializes a consumed checkpoint without resending the queued input") {
        val directory = Files.createTempDirectory("kinuvo-consumption-checkpoint")
        val home = Path(directory.toString())
        val fake = FakeHarness { reply("done") }
        val server = TestServer.start(home = home, diskDatabase = true, harnesses = listOf(fake), scenario = { externalAgent(fake, "work") })
        try {
            val session = server.startSession(receiptAgent).id
            assertIs<Outcome.Ok<JsonElement>>(server.runtime.operations.invoke(ChatOperations.Stop.name,
                ProtocolJson.encodeToJsonElement(StopParams.serializer(), StopParams(session)), Credential(server.auth.sessionToken())))
            val params = SendParams(receiptAgent, session, "input", submissionId = "queued", delivery = SendDelivery.Queue)
            val original = server.sendReceipt(params)
            server.stop()
            lateinit var consumption: SubmissionConsumption
            KinuvoDatabase.open(Path(home, KinuvoDatabase.FILE_NAME).toString(), Dispatchers.IO).use { database ->
                val recovery = RoomExecutionRecoveryStore(database)
                val record = recovery.load().single()
                consumption = SubmissionConsumption("recovered-run", record.generation, SubmissionOutcome.Consumed)
                // The durable state at a crash after checkpoint settlement, before its log materialization.
                database.transaction {
                    recovery.save(record.copy(submissions = mapOf("queued" to null), admission = listOf(
                        SessionEntry.RunStarted("recovered-run", "user", record.connection.id), SessionEntry.UserMessage("input", submissionId = "queued"))))
                    database.inbox.delete(session)
                    database.submissions.settle(session.value, original.runId.value, consumption)
                }
            }
            TestServer.start(home = home, diskDatabase = true, harnesses = listOf(fake), scenario = { externalAgent(fake, "work") }).use { restarted ->
                val entries = restarted.harness.log.entries(receiptAgent, session)
                assertEquals(1, entries.filterIsInstance<SessionEntry.UserMessage>().count { it.submissionId == "queued" })
                assertTrue(entries.any { it is SessionEntry.RunEnded && it.runId == "recovered-run" })
                assertEquals(consumption, restarted.harness.database!!.submissions.get(session.value, "queued", System.currentTimeMillis())?.consumption)
                assertTrue(RoomInboxJournal(restarted.harness.database!!).load().isEmpty())
                val before = fake.sessions.sumOf { it.prompts.size }
                assertEquals(original, restarted.sendReceipt(params))
                assertEquals(before, fake.sessions.sumOf { it.prompts.size })
                assertEquals(entries, restarted.harness.log.entries(receiptAgent, session))
            }
        } finally {
            server.stop()
            @OptIn(ExperimentalPathApi::class) directory.deleteRecursively()
        }
    }

    for (crash in listOf(true, false)) {
        test("a disk crash ${if (crash) "before" else "after"} settlement commit keeps the inbox input and link consistent") {
            val directory = Files.createTempDirectory("kinuvo-settlement-crash")
            val home = Path(directory.toString())
            val server = TestServer.start(home = home, diskDatabase = true, scenario = { agent("work") })
            try {
                val session = server.startSession(receiptAgent).id
                val database = requireNotNull(server.harness.database)
                val receipts = server.harness.submissionReceipts
                val inbox = RunInbox<Unit, Unit>(RoomInboxJournal(database))
                val params = SendParams(receiptAgent, session, "input", submissionId = "submission", delivery = SendDelivery.Queue)
                val original = SendResult(session, RunId("queued"), "input", queued = true)
                inbox.enqueue(receiptAgent, session, Queued(InboxMessage("queued", params, "User"), QueuedMessage("queued", "input"), Unit)) { write ->
                    receipts.admit(database, params, original, write)
                }
                assertNotNull(inbox.take(session))
                val before = server.harness.log.entries(receiptAgent, session)
                val consumption = SubmissionConsumption("restored-run", "attempt", SubmissionOutcome.Consumed)
                receipts.settlementWritten = { if (crash) error("crash before commit") }
                suspend fun consume() = server.harness.log.appendCommitted(receiptAgent, session,
                    listOf(SessionEntry.RunStarted("restored-run", "user", "builtin"), SessionEntry.UserMessage("input", submissionId = "queued"))) { write ->
                    inbox.ack(session, "queued") { ack -> receipts.settle(database, session, "queued", consumption) { write(); ack() } }
                }
                if (crash) {
                    assertFailsWith<IllegalStateException> { consume() }
                    assertEquals(before, server.harness.log.entries(receiptAgent, session))
                    assertEquals("queued", inbox.claims(session).single().message.id)
                    assertNull(database.submissions.get(session.value, "submission", System.currentTimeMillis())?.consumption)
                    inbox.pause(receiptAgent, session, durable = true)
                } else {
                    consume()
                    assertTrue(inbox.claims(session).isEmpty())
                    assertTrue(RoomInboxJournal(database).load().isEmpty())
                }
                receipts.settlementWritten = {}
                server.stop()
                TestServer.start(home = home, diskDatabase = true).use { restarted ->
                    assertEquals(original, restarted.sendReceipt(params))
                    val stored = restarted.harness.database!!.submissions.get(session.value, "submission", System.currentTimeMillis())
                    if (crash) {
                        assertNull(stored?.consumption)
                        assertEquals(listOf("queued"), RoomInboxJournal(restarted.harness.database!!).load().single().queued.map { it.id })
                        assertTrue(restarted.harness.log.entries(receiptAgent, session).none { it is SessionEntry.UserMessage })
                    } else {
                        assertEquals(consumption, stored?.consumption)
                        assertTrue(RoomInboxJournal(restarted.harness.database!!).load().isEmpty())
                        assertEquals(1, restarted.harness.log.entries(receiptAgent, session).filterIsInstance<SessionEntry.UserMessage>().size)
                    }
                }
            } finally {
                server.harness.submissionReceipts.settlementWritten = {}
                server.stop()
                @OptIn(ExperimentalPathApi::class) directory.deleteRecursively()
            }
        }
    }

    test("receipt retention evicts by count and age without extending on reads") {
        var now = 1L
        KinuvoDatabase.inMemory(Dispatchers.IO).use { database ->
            val receipts = SubmissionReceipts(database.submissions) { now }
            val session = SessionId("session")
            fun params(id: Int) = SendParams(receiptAgent, session, "secret content", submissionId = "$id")
            repeat(SUBMISSION_RECEIPT_LIMIT + 1) { id -> receipts.put(params(id), SendResult(session, RunId("run-$id"), "secret content", queued = true)) }
            assertNull(receipts.get(params(0)))
            assertNotNull(receipts.get(params(1)))
            val latest = assertNotNull(receipts.get(params(SUBMISSION_RECEIPT_LIMIT)))
            assertFalse(latest.inputHash.contains("secret"))
            assertEquals(64, latest.inputHash.length)
            now += SUBMISSION_RECEIPT_RETENTION_MILLIS - 1
            assertNotNull(receipts.get(params(1)))
            now++
            assertNull(receipts.get(params(1)))
        }
    }

    test("a reused id after eviction is admitted again") {
        TestServer.start(scenario = { agent("work") }).use { server ->
            val session = server.startSession(receiptAgent).id
            server.runtime.operations.invoke(ChatOperations.Stop.name, ProtocolJson.encodeToJsonElement(StopParams.serializer(), StopParams(session)), Credential(server.auth.sessionToken()))
            val params = SendParams(receiptAgent, session, "old", submissionId = "old", delivery = SendDelivery.Queue)
            server.sendReceipt(params)
            repeat(SUBMISSION_RECEIPT_LIMIT) { index -> server.sendReceipt(params.copy(submissionId = "next-$index")) }
            val reused = server.sendReceipt(params.copy(text = "new"))
            assertTrue(reused.queued)
            assertEquals("new", reused.message)
        }
    }
}
