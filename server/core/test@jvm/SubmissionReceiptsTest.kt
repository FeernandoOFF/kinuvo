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
import kinuvo.server.storage.SUBMISSION_RECEIPT_LIMIT
import kinuvo.server.storage.SUBMISSION_RECEIPT_RETENTION_MILLIS
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.testing.RealTime
import kinuvo.testing.server.FakeHarness
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.CompletableDeferred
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
