@file:RealTime

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.execution.*
import kinuvo.protocol.operation.Unary
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.protocol.session.*
import kinuvo.testing.RealTime
import kinuvo.testing.server.TestServer
import kinuvo.testing.server.FakeHarness
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlin.test.*

private suspend fun <P, R> TestServer.remote(operation: Unary<P, R, ExecutionError>, token: String, params: P): Outcome<JsonElement> =
    runtime.operations.invoke(operation.name, ProtocolJson.encodeToJsonElement(operation.params, params), Credential(token))

private suspend fun <P, R> TestServer.remoteResult(operation: Unary<P, R, ExecutionError>, token: String, params: P): R =
    ProtocolJson.decodeFromJsonElement(operation.result, assertIs<Outcome.Ok<JsonElement>>(remote(operation, token, params)).value)

val RemoteOperationsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("two grants and two Agents isolate every operation and view") {
        val external = FakeHarness()
        TestServer.start(harnesses = listOf(external), scenario = { agent("a"); externalAgent(external, "b") }).use { server ->
            val links = server.runtime.remoteLinks
            val agents = listOf(AgentId("a"), AgentId("b"))
            val tokens = listOf("one", "two").map { links.grant(ExposureGrant(it, agents.toSet())) }
            val sessions = tokens.map { token -> agents.map { server.remoteResult(ExecutionOperations.RemoteCreate, token, RemoteCreateParams(it, PolicyCeiling(tolerance = "full"))).id } }
            for ((grant, token) in tokens.withIndex()) {
                assertEquals(agents.toSet(), server.remoteResult(ExecutionOperations.RemoteAgents, token, Unit).map { it.id }.toSet())
                for ((owner, ids) in sessions.withIndex()) for ((index, id) in ids.withIndex()) for (agent in agents) {
                    val allowed = grant == owner && agent == agents[index]
                    val params = SessionParams(agent, id)
                    val subscribe = SubscribeParams(agent, id)
                    val opened = server.runtime.operations.open(ExecutionOperations.RemoteSession.name,
                        ProtocolJson.encodeToJsonElement(SubscribeParams.serializer(), subscribe), Credential(token))
                    val operations = listOf(
                        server.remote(ExecutionOperations.RemoteCancel, token, params),
                        server.remote(ExecutionOperations.RemoteAnswer, token, RemoteAnswerParams(agent, RespondParams(id, InteractionId("missing"), InteractionAnswer.Harness(JsonNull)))),
                        server.remote(ExecutionOperations.RemoteHistory, token, HistoryRangeParams(agent, id, 0, 1, null)),
                    )
                    if (allowed) {
                        operations.forEach { assertIs<Outcome.Ok<*>>(it) }
                        assertIs<ViewUpdate.Snapshot>(withTimeout(5_000) { assertIs<Outcome.Ok<kotlinx.coroutines.flow.Flow<ViewUpdate>>>(opened).value.first() })
                    } else {
                        (operations + opened).forEach { assertEquals(WireErrorCode.Forbidden, assertIs<Outcome.Failed>(it).error.code) }
                        val sent = server.remote(ExecutionOperations.RemoteSend, token, RemoteSendParams(SendParams(agent, id, "forbidden", submissionId = "no"), PolicyCeiling(tolerance = "full")))
                        assertEquals(WireErrorCode.Forbidden, assertIs<Outcome.Failed>(sent).error.code)
                    }
                }
                for (operation in listOf(SessionOperations.Subscribe.name, SessionOperations.Sessions.name)) {
                    val denied = if (operation == SessionOperations.Subscribe.name) server.runtime.operations.invoke(operation,
                        ProtocolJson.encodeToJsonElement(SubscribeParams.serializer(), SubscribeParams(agents[0], sessions[grant][0])), Credential(token))
                    else server.runtime.operations.open(operation, ProtocolJson.encodeToJsonElement(SessionListParams.serializer(), SessionListParams(agents[0])), Credential(token))
                    assertEquals(WireErrorCode.Forbidden, assertIs<Outcome.Failed>(denied).error.code)
                }
            }
            val narrow = links.grant(ExposureGrant("narrow", setOf(agents[0])))
            assertEquals(listOf(agents[0]), server.remoteResult(ExecutionOperations.RemoteAgents, narrow, Unit).map { it.id })
            assertEquals(WireErrorCode.Forbidden, assertIs<Outcome.Failed>(server.remote(ExecutionOperations.RemoteCreate, narrow, RemoteCreateParams(agents[1], PolicyCeiling(tolerance = "full")))).error.code)
            val ordinary = server.startSession(agents[0]).id
            assertEquals(WireErrorCode.Forbidden, assertIs<Outcome.Failed>(server.remote(ExecutionOperations.RemoteCancel, tokens[0], SessionParams(agents[0], ordinary))).error.code)
        }
    }

    test("creation and claim roll back together before publishing a Session") {
        TestServer.start(scenario = { agent("a") }).use { server ->
            val agent = AgentId("a")
            val links = server.runtime.remoteLinks
            val token = links.grant(ExposureGrant("one", setOf(agent)))
            val log = server.harness.log
            val before = log.sessions(agent)
            var published = false
            val registration = log.onChange { published = true }
            var created: SessionId? = null
            try {
                assertFailsWith<IllegalStateException> {
                    log.createSession(agent, "", null) { info ->
                        created = info.id
                        links.claim(token, agent, info.id)
                        error("rollback after claim")
                    }
                }
                assertNotNull(created)
                assertEquals(before, log.sessions(agent))
                assertTrue(log.entries(agent, created).isEmpty())
                assertFalse(links.owns(token, agent, created))
                assertFalse(published)
            } finally { registration.close() }
        }
    }

    test("unconfirmed ceilings refuse sends and Session settings cannot remove a confirmed ceiling") {
        TestServer.start(scenario = { agent("a") }).use { server ->
            val agent = AgentId("a")
            val token = server.runtime.remoteLinks.grant(ExposureGrant("origin", setOf(agent)))
            val strict = PolicyCeiling(tolerance = "strict")
            val full = PolicyCeiling(tolerance = "full")
            val session = server.remoteResult(ExecutionOperations.RemoteCreate, token, RemoteCreateParams(agent, strict)).id
            assertEquals(RemotePolicyConfirmation(strict, true), server.remoteResult(ExecutionOperations.RemotePolicy, token, RemotePolicyParams(agent, strict, session)))
            assertEquals(RemotePolicyConfirmation(full, false), server.remoteResult(ExecutionOperations.RemotePolicy, token, RemotePolicyParams(agent, full, session)))
            val refused = server.remote(ExecutionOperations.RemoteSend, token, RemoteSendParams(SendParams(agent, session, "blocked", submissionId = "one"), full))
            assertEquals(WireErrorCode.InvalidParams, assertIs<Outcome.Failed>(refused).error.code)
            assertTrue(server.harness.store.entries(agent, session).none { it is SessionEntry.RunStarted })
            val owner = requireNotNull(server.harness.store.agents().firstOrNull { it.id == agent })
            server.harness.updateSettings(owner, session) { SessionSettings(approvals = "full") }
            assertEquals(strict, server.harness.store.session(agent, session).settings.policyCeiling)
        }
    }

    test("send requires a submission and reuses start and queue receipts") {
        val hold = CompletableDeferred<Unit>()
        TestServer.start(script = { on("hello") { reply("done", after = hold) } }, scenario = { agent("a") }).use { server ->
            val agent = AgentId("a")
            val token = server.runtime.remoteLinks.grant(ExposureGrant("one", setOf(agent)))
            val session = server.remoteResult(ExecutionOperations.RemoteCreate, token, RemoteCreateParams(agent, PolicyCeiling(tolerance = "full"))).id
            val params = SendParams(agent, session, "hello", submissionId = "first")
            assertEquals(WireErrorCode.InvalidParams, assertIs<Outcome.Failed>(server.remote(ExecutionOperations.RemoteSend, token, RemoteSendParams(params.copy(submissionId = null), PolicyCeiling(tolerance = "full")))).error.code)
            val first = server.remoteResult(ExecutionOperations.RemoteSend, token, RemoteSendParams(params, PolicyCeiling(tolerance = "full")))
            assertFalse(first.queued)
            assertEquals(first, server.remoteResult(ExecutionOperations.RemoteSend, token, RemoteSendParams(params, PolicyCeiling(tolerance = "full"))))
            assertEquals(WireErrorCode.Conflict, assertIs<Outcome.Failed>(server.remote(ExecutionOperations.RemoteSend, token, RemoteSendParams(params.copy(text = "different"), PolicyCeiling(tolerance = "full")))).error.code)
            val queued = params.copy(submissionId = "queued")
            val receipts = coroutineScope { List(8) { async { server.remoteResult(ExecutionOperations.RemoteSend, token, RemoteSendParams(queued, PolicyCeiling(tolerance = "full"))) } }.awaitAll() }
            val receipt = receipts.first()
            assertTrue(receipt.queued)
            assertEquals(listOf(receipt), receipts.distinct())
            assertEquals(receipt, server.remoteResult(ExecutionOperations.RemoteSend, token, RemoteSendParams(queued, PolicyCeiling(tolerance = "full"))))
            server.runtime.remoteLinks.grant(ExposureGrant("one", setOf(agent)))
            assertEquals(WireErrorCode.Unauthenticated, assertIs<Outcome.Failed>(server.remote(ExecutionOperations.RemoteSend, token, RemoteSendParams(queued, PolicyCeiling(tolerance = "full")))).error.code)
            hold.complete(Unit)
        }
    }

    test("the view cutoff bounds history recovery while live commits and fenced events continue") {
        TestServer.start(scenario = { agent("a") }).use { server -> coroutineScope {
            val agent = AgentId("a")
            val token = server.runtime.remoteLinks.grant(ExposureGrant("one", setOf(agent)))
            val session = server.remoteResult(ExecutionOperations.RemoteCreate, token, RemoteCreateParams(agent, PolicyCeiling(tolerance = "full"))).id
            val log = server.harness.log
            repeat(8) { log.append(agent, session, SessionEntry.UserMessage("$it")) }
            val snapshot = CompletableDeferred<SessionSnapshot>()
            val delta = CompletableDeferred<SessionChange.Entry>()
            val run = CompletableDeferred<SessionChange.Run>()
            val opened = assertIs<Outcome.Ok<kotlinx.coroutines.flow.Flow<ViewUpdate>>>(server.runtime.operations.open(ExecutionOperations.RemoteSession.name,
                ProtocolJson.encodeToJsonElement(SubscribeParams.serializer(), SubscribeParams(agent, session, limit = 2)), Credential(token))).value
            val watching = async {
                opened.collect { update -> when (update) {
                    is ViewUpdate.Snapshot -> snapshot.complete(ProtocolJson.decodeFromJsonElement(SessionSnapshot.serializer(), update.payload))
                    is ViewUpdate.Delta -> when (val change = ProtocolJson.decodeFromJsonElement(RemoteSessionDelta.serializer(), update.payload).change) {
                        is SessionChange.Entry -> delta.complete(change)
                        is SessionChange.Run -> run.complete(change)
                        else -> Unit
                    }
                } }
            }
            try {
                val cutoff = withTimeout(5_000) { snapshot.await() }
                assertTrue(cutoff.firstSeq > 0)
                log.append(agent, session, SessionEntry.UserMessage("after"))
                assertEquals(cutoff.seq, withTimeout(5_000) { delta.await() }.seq)
                log.publish(agent, session, AgentEvent.RunStarted(RunId("run")))
                val event = withTimeout(5_000) { run.await() }
                assertEquals("run", event.runId)
                assertEquals(0, event.index)
                val entries = mutableListOf<SessionChange.Entry>()
                var after = 0
                while (after < cutoff.seq) {
                    val page = server.remoteResult(ExecutionOperations.RemoteHistory, token, HistoryRangeParams(agent, session, after, cutoff.seq, cutoff.rewrite, 2))
                    entries += page.entries
                    after = page.next
                }
                assertEquals((0 until cutoff.seq).toList(), entries.map { it.seq })
                assertFalse(entries.any { (it.entry as? SessionEntry.UserMessage)?.text == "after" })
                log.discard(agent, session, setOf(1))
                assertEquals(WireErrorCode.Conflict, assertIs<Outcome.Failed>(server.remote(ExecutionOperations.RemoteHistory, token,
                    HistoryRangeParams(agent, session, 0, cutoff.seq, cutoff.rewrite))).error.code)
            } finally { watching.cancelAndJoin() }
        } }
    }
}
