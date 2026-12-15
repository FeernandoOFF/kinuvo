@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.device.DeviceOperations
import kinuvo.app.NotificationActionsTestFixture.Wire
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.app.connection.*
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.connection.*
import kinuvo.protocol.push.PushKind
import kinuvo.protocol.push.PushMessage
import kinuvo.protocol.session.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlin.test.*

private class NotificationActionsTestFixture {
    val prefs = MemoryPreferences()
    val wire = Wire()
    val servers = Servers(prefs, credentials = prefs.credentials, sdkTransport = { DirectTransport(wire, "", backgroundScoped = true, dispatcher = Dispatchers.Unconfined) })
    val actions = NotificationActions(servers, Device("phone"), UnconfinedTestDispatcher())
    val reply = PushMessage("", "", AgentId("agent"), SessionId("session"), serverId = "server", kind = PushKind.Reply)
    val approval = reply.copy(kind = PushKind.Approval, approvalId = InteractionId("approval"))

    fun remember() = servers.remember(Server.Remote("https://saved"), "saved-token", "server", "Home")

    class Wire : ScriptRuntime() {
        val requests = mutableListOf<ScriptRequest>()

        var accept = true
        var serverId = "server"
        override suspend fun handle(request: ScriptRequest) {
            requests += request
            when (request.method) {
                ConnectionOperations.Connect.name -> respond(request, ConnectionOperations.Connect, ConnectResult("saved-token", "Home", capabilities = ServerCapabilities(serverId), management = true))
                DeviceOperations.Presence.name -> respond(request, DeviceOperations.Presence, Unit)
                ChatOperations.Send.name -> respond(request, ChatOperations.Send, SendResult(SessionId("session"), RunId("run"), "hello"))
                SessionOperations.Respond.name -> respond(request, SessionOperations.Respond, accept)
                else -> error("Unexpected method")
            }
        }
        private suspend fun <P, R> respond(request: ScriptRequest, method: RequestType<P, R>, value: R) {
            request.complete(Outcome.Ok(ProtocolJson.encodeToJsonElement(method.result, value)))
        }
        override suspend fun close() {}
    }
}

val NotificationActionsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { NotificationActionsTestFixture() } asContextForEach {
        test("reply uses saved credentials and session without selecting server", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    remember()
                    assertTrue(actions.perform(reply, NotificationAction.Reply("hello")))
                    val connect = wire.requests.first { it.method == ConnectionOperations.Connect.name }
                    val params = ProtocolJson.decodeFromJsonElement(ConnectionOperations.Connect.params, connect.params)
                    assertEquals("saved-token", params.token)
                    assertTrue(wire.toolRegistrations.isEmpty())
                    val send = wire.requests.single { it.method == ChatOperations.Send.name }
                    assertEquals(SendParams(AgentId("agent"), SessionId("session"), "hello"), ProtocolJson.decodeFromJsonElement(ChatOperations.Send.params, send.params))
                    assertNull(servers.current)
                    assertFalse(ProtocolJson.decodeFromJsonElement(DeviceOperations.Presence.params, wire.requests.first { it.method == DeviceOperations.Presence.name }.params).active)
                }
            }
        }

        test("tailcat notifications use the endpoint factory and saved token", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    servers.remember(Server.Remote("tailcat:notification", transport = RemoteTransport.Tailcat, tailcatLink = "private-link"), "saved-token", "server", "Home")
                    assertTrue(actions.perform(reply, NotificationAction.Reply("hello")))
                    val params = ProtocolJson.decodeFromJsonElement(ConnectionOperations.Connect.params, wire.requests.first { it.method == ConnectionOperations.Connect.name }.params)
                    assertEquals("saved-token", params.token)
                    assertNull(servers.current)
                }
            }
        }

        test("approvals are allow once and plain deny", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    remember()
                    assertTrue(actions.perform(approval, NotificationAction.Allow))
                    assertTrue(actions.perform(approval, NotificationAction.Deny))
                    val params = wire.requests.filter { it.method == SessionOperations.Respond.name }.map { ProtocolJson.decodeFromJsonElement(SessionOperations.Respond.params, it.params) }
                    val request = InteractionId("approval")
                    assertEquals(listOf(
                        RespondParams(SessionId("session"), request, InteractionAnswer.Approval(ApprovalDecision.AllowOnce)),
                        RespondParams(SessionId("session"), request, InteractionAnswer.Approval(ApprovalDecision.Deny())),
                    ), params)
                }
            }
        }

        test("malformed unknown and unpaired messages do not connect", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertFalse(actions.perform(reply, NotificationAction.Reply("hello")))
                    remember()
                    assertFalse(actions.perform(reply, NotificationAction.Reply(" ")))
                    assertFalse(actions.perform(reply.copy(sessionId = null), NotificationAction.Reply("hello")))
                    assertFalse(actions.perform(reply.copy(kind = PushKind.Other), NotificationAction.Reply("hello")))
                    assertFalse(actions.perform(approval.copy(sessionId = null), NotificationAction.Allow))
                    assertFalse(actions.perform(reply, NotificationAction.Allow))
                    servers.unpair(servers.find("server") as Server.Remote)
                    assertFalse(actions.perform(reply, NotificationAction.Reply("hello")))
                    assertEquals(emptyList(), wire.requests)
                }
            }
        }

        test("rejection and wrong identity fail", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    remember()
                    wire.accept = false
                    assertFalse(actions.perform(approval, NotificationAction.Deny))
                    wire.serverId = "other"
                    assertFalse(actions.perform(reply, NotificationAction.Reply("hello")))
                    assertFalse(wire.requests.any { it.method == ChatOperations.Send.name })
                    assertEquals("Couldn't reach Home, open Kinuvo", actions.failure("server"))
                }
            }
        }

        test("embedded server and timeout use the same path", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var slow = false
                    val embedded = object : EmbeddedServer {
                        override suspend fun endpoint(): Endpoint {
                            if (slow) delay(30_000)
                            return Endpoint("local:", "local", transport = { DirectTransport(wire, "", backgroundScoped = true, dispatcher = UnconfinedTestDispatcher(testScheduler)) })
                        }
                    }
                    val own = Servers(prefs, embedded, prefs.credentials)
                    own.remember(Server.Embedded, "local", "server")
                    val handler = NotificationActions(own, Device("phone"), UnconfinedTestDispatcher(testScheduler))
                    assertTrue(handler.perform(reply, NotificationAction.Reply("hello")))
                    slow = true
                    assertFalse(handler.perform(reply, NotificationAction.Reply("hello")))
                }
            }
        }
    }
}
