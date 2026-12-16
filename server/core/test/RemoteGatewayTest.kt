package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.raise.context.either
import kinuvo.harness.*
import kinuvo.server.execution.*
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.surface.*
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.*
import kotlinx.io.files.Path

private class RemoteGatewayTestFixture {
    suspend fun RemoteGateway.attempt(token: String, call: RemoteExecutionCall): Either<ExecutionError, RemoteExecutionResult> = either { call(token, call) }

    suspend fun RemoteGateway.result(token: String, call: RemoteExecutionCall) = attempt(token, call).getOrElse { fail(it.message) }
}

val RemoteGatewayTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RemoteGatewayTestFixture() } asContextForEach {
        test("surface action survives remote wire and send", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val links = testRemoteLinks()
                    val token = links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                    links.claim(token, AgentId("agent"), SessionId("session"))
                    val context = buildJsonObject { put("name", "Alex") }
                    val action = SurfaceAction(ToolCallId("call"), "plan", "save", "submit", context, context)
                    var received: SurfaceAction? = null
                    val gateway = RemoteGateway(links, { listOf(AgentInfo(AgentId("agent"), "Agent", "")) },
                        { error("No create") }, { _, id -> ExecutionSnapshot(SessionId(id)) },
                        { _, _, text, value -> assertEquals("Save plan", text); received = value },
                        { _, _ -> }, { _, _ -> true })
                    val original = RemoteExecutionCall(AgentId("agent"), SessionId("session"), "send", "Save plan", surfaceAction = action)
                    val decoded = ProtocolJson.decodeFromString(RemoteExecutionCall.serializer(), ProtocolJson.encodeToString(RemoteExecutionCall.serializer(), original))
                    gateway.result(token, decoded)
                    assertEquals(action, received)
                }
            }
        }

        test("cleartext remote links persist and still validate addresses") {
            with(it) {
                var stored = RemoteSecrets()
                val links = testRemoteLinks(persist = { stored = it })
                val link = SaveRemoteLink("studio", "http://studio.example.com:8787", "code")
                links.save(link)
                assertEquals(link, testRemoteLinks(stored).link("studio"))
                assertFailsWith<IllegalArgumentException> { links.save(link.copy(url = "http://user:password@example.com")) }
                assertEquals(link, links.link("studio"))
            }
        }

        test("revoke during create disposes unclaimed execution", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val links = testRemoteLinks()
                    val token = links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                    var disposed = false
                    val gateway = RemoteGateway(links,
                        { listOf(AgentInfo(AgentId("agent"), "Agent", "")) },
                        { links.revoke("friend"); ExecutionSnapshot(SessionId("created")) },
                        { _, id -> ExecutionSnapshot(SessionId(id)) },
                        { _, _, _, _ -> }, { _, _ -> }, { _, _ -> true },
                        { agent, id -> assertEquals("agent", agent); assertEquals("created", id); disposed = true })
                    assertFailsWith<IllegalArgumentException> { gateway.attempt(token, RemoteExecutionCall(AgentId("agent"), action = "create")) }
                    assertTrue(disposed)
                    assertFalse(links.owns(token, AgentId("agent"), SessionId("created")))
                    assertTrue(links.grants().isEmpty())
                }
            }
        }

        test("exposure is checked for every operation", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val database = inMemoryDatabase(Path("unused"))
                    val links = testRemoteLinks(database = database)
                    val token = links.grant(ExposureGrant("friend", setOf(AgentId("allowed"), AgentId("cycle"))))
                    var creates = 0
                    val gateway = RemoteGateway(links,
                        { listOf(AgentInfo(AgentId("allowed"), "A", ""), AgentInfo(AgentId("private"), "B", ""), AgentInfo(AgentId("cycle"), "C", "", executionKind = ExecutionKind.Remote)) },
                        { creates++; ExecutionSnapshot(SessionId("source-session")) },
                        { agent, id -> require(agent == "allowed" && id == "source-session"); ExecutionSnapshot(SessionId(id)) },
                        { _, _, _, _ -> }, { _, _ -> }, { _, _ -> true })
                    assertEquals(listOf("allowed"), gateway.result(token, RemoteExecutionCall()).agents.map { it.id.value })
                    assertEquals(ExecutionError.NotExposed, gateway.attempt(token, RemoteExecutionCall(AgentId("private"), action = "create")).leftOrNull())
                    assertEquals(ExecutionError.NotExposed, gateway.attempt(token, RemoteExecutionCall(AgentId("cycle"), action = "create")).leftOrNull())
                    assertEquals(0, creates)
                    assertEquals("source-session", gateway.result(token, RemoteExecutionCall(AgentId("allowed"), action = "create")).snapshot?.sessionId?.value)
                    assertEquals(ExecutionError.NotGranted, gateway.attempt(token, RemoteExecutionCall(AgentId("allowed"), SessionId("other-session"), "cancel")).leftOrNull())
                    assertTrue(testRemoteLinks(database = database).owns(token, AgentId("allowed"), SessionId("source-session")))
                    val otherToken = links.grant(ExposureGrant("other", setOf(AgentId("allowed"))))
                    for (action in listOf("snapshot", "send", "cancel", "answer")) {
                        assertEquals(ExecutionError.NotGranted, gateway.attempt(otherToken, RemoteExecutionCall(AgentId("allowed"), SessionId("source-session"), action, text = "bad", requestId = InteractionId("q"), answer = InteractionAnswer.Harness(JsonNull))).leftOrNull())
                    }
                    links.revoke("friend")
                    assertEquals(ExecutionError.AccessRevoked, gateway.attempt(token, RemoteExecutionCall(AgentId("allowed"), SessionId("source-session"), "snapshot")).leftOrNull())
                }
            }
        }

        test("normalized null answer survives remote wire decoding", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val links = testRemoteLinks()
                    val token = links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                    links.claim(token, AgentId("agent"), SessionId("session"))
                    var received: RespondParams? = null
                    val gateway = RemoteGateway(links, { listOf(AgentInfo(AgentId("agent"), "Agent", "")) },
                        { error("No create") }, { _, id -> ExecutionSnapshot(SessionId(id)) }, { _, _, _, _ -> }, { _, _ -> },
                        { _, answer -> received = answer; true })
                    val original = RemoteExecutionCall(AgentId("agent"), SessionId("session"), "answer", requestId = InteractionId("request"), answer = InteractionAnswer.Harness(JsonNull))
                    val decoded = ProtocolJson.decodeFromString(RemoteExecutionCall.serializer(), ProtocolJson.encodeToString(RemoteExecutionCall.serializer(), original))
                    assertTrue(gateway.result(token, decoded).accepted)
                    assertEquals(RespondParams(SessionId("session"), InteractionId("request"), InteractionAnswer.Harness(JsonNull)), received)
                }
            }
        }

        test("tunnel links keep their secret private and grants keep their phone") {
            with(it) {
                var saved = RemoteSecrets()
                val links = testRemoteLinks(persist = { saved = it })
                val link = links.saveTunnel("studio", "tunnel-secret", "code")
                assertTrue(link.url.startsWith("tailcat:"))
                assertEquals("tunnel-secret", testRemoteLinks(saved).tunnel("studio"))
                assertEquals(link, testRemoteLinks(saved).link("studio"))
                links.save(SaveRemoteLink("studio", "http://127.0.0.1:9999", "code"))
                assertNull(links.tunnel("studio"))

                val token = links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                links.bind(token, "nodekey:phone")
                assertEquals("nodekey:phone", links.grant("friend")!!.phone)
                assertEquals(setOf("nodekey:phone"), links.phones())
                links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                assertNull(links.grant("friend")!!.phone)
            }
        }

        test("secrets never enter catalog") {
            with(it) {
                var saved = RemoteSecrets()
                val links = testRemoteLinks(persist = { saved = it })
                val token = links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                links.save(SaveRemoteLink("host", "http://127.0.0.1:9999", token))
                assertEquals(setOf(AgentId("agent")), links.exposure(token))
                assertFalse(ProtocolJson.encodeToString(ExecutionCatalog.serializer(), ExecutionCatalog(emptyList(), emptyList())).contains(token))
            }
        }
    }
}
