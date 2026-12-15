package kinuvo.server

import kinuvo.testing.testNow

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlinx.io.files.Path
import kinuvo.testing.harness.TemporaryDirectories
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import kinuvo.protocol.push.WebPush
import kinuvo.server.plugin.Notification
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.push.PushKind
import kinuvo.protocol.push.PushMessage
import kinuvo.protocol.push.PushSubscription
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.channels.Channel
import java.security.interfaces.ECPublicKey
import kotlin.test.*

private class DevicePushTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val auth = DeviceAuth { testNow() }
    val keys = WebPush.newKeyPair()
    val secret = WebPush.newAuthSecret()

    suspend fun open() = apply { auth.load(inMemoryDatabase(Path("unused"))) }
    suspend fun pair(name: String) = assertNotNull(auth.authenticate(name, null, auth.currentPairingCode()))
    fun subscription(endpoint: String, urgent: Boolean = true, activity: Boolean = true) =
        PushSubscription(endpoint, WebPush.base64(WebPush.encode(keys.public as ECPublicKey)), WebPush.base64(secret), urgent, activity)
}

val DevicePushTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DevicePushTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("subscribed Devices get an encrypted Notification", testConfig = TestConfig.testScope(true)) {
            with(open()) {
                with(it.testScope) {
                    auth.setPush(pair("phone"), subscription("https://relay.test/v1/fcm/a"))
                    pair("laptop")
                    val sent = mutableListOf<Pair<String, ByteArray>>()
                    val push = WebPushDevices(auth, "server-1", HttpClient(MockEngine { request ->
                        sent += request.url.toString() to (request.body as OutgoingContent.ByteArrayContent).bytes()
                        assertEquals("aes128gcm", request.headers["Content-Encoding"])
                        assertEquals("high", request.headers["Urgency"])
                        respond("", HttpStatusCode.Created)
                    }))
                    assertEquals(Pushed(1), push.send(Notification("Kinuvo needs an Approval", "shell: rm -rf build", AgentId("agent"), SessionId("session"), urgent = true)))
                    val (url, body) = sent.single()
                    assertEquals("https://relay.test/v1/fcm/a", url)
                    val message = ProtocolJson.decodeFromString(PushMessage.serializer(), WebPush.decrypt(body, keys, secret).decodeToString())
                    assertEquals(PushMessage("Kinuvo needs an Approval", "shell: rm -rf build", AgentId("agent"), SessionId("session"), true, "server-1"), message)
                }
            }
        }

        test("a reply is pushed at high urgency so Doze doesn't hold it", testConfig = TestConfig.testScope(true)) {
            with(open()) {
                with(it.testScope) {
                    auth.setPush(pair("phone"), subscription("https://relay.test/v1/fcm/a"))
                    val urgency = mutableListOf<String?>()
                    val push = WebPushDevices(auth, "server-1", HttpClient(MockEngine { request ->
                        urgency += request.headers["Urgency"]
                        respond("", HttpStatusCode.Created)
                    }))
                    push.send(Notification("Kinuvo", "Done", AgentId("agent"), SessionId("session"), kind = PushKind.Reply))
                    assertEquals(listOf<String?>("high"), urgency)
                }
            }
        }

        test("Devices receive only Notifications their enabled channels can show", testConfig = TestConfig.testScope(true)) {
            with(open()) {
                with(it.testScope) {
                    auth.setPush(pair("approvals"), subscription("https://relay.test/urgent", activity = false))
                    auth.setPush(pair("replies"), subscription("https://relay.test/activity", urgent = false))
                    auth.setPush(pair("all"), subscription("https://relay.test/all"))
                    auth.setPush(pair("none"), subscription("https://relay.test/none", urgent = false, activity = false))
                    val sent = Channel<String>(Channel.UNLIMITED)
                    WebPushDevices(auth, "server-1", HttpClient(MockEngine { request ->
                        sent.send(request.url.toString())
                        respond("", HttpStatusCode.Created)
                    })).use { push ->
                        for (notification in listOf(
                            Notification("Approval", "Allow?", urgent = true, kind = PushKind.Approval),
                            Notification("Question", "Which one?", urgent = true),
                            Notification("Reply", "Done", kind = PushKind.Reply),
                            Notification("Routine", "Done"),
                        )) {
                            assertEquals(Pushed(2), push.send(notification))
                            val channel = if (notification.urgent) "urgent" else "activity"
                            assertEquals(setOf("https://relay.test/$channel", "https://relay.test/all"), setOf(sent.receive(), sent.receive()))
                        }
                    }
                }
            }
        }

        test("a gone endpoint is forgotten", testConfig = TestConfig.testScope(true)) {
            with(open()) {
                with(it.testScope) {
                    auth.setPush(pair("phone"), subscription("https://relay.test/v1/apns/production/b"))
                    assertEquals(0, WebPushDevices(auth, "server-1", HttpClient(MockEngine { respond("", HttpStatusCode.Gone) })).send(Notification("t", "b")).delivered)
                    assertEquals(emptyList(), auth.pushSubscriptions())
                }
            }
        }

        test("endpoints must be https and belong to one Device") {
            with(open()) {
                val phone = pair("phone")
                assertFailsWith<IllegalArgumentException> { auth.setPush(phone, subscription("http://relay.test/x")) }
                auth.setPush(phone, subscription("https://relay.test/x"))
                auth.setPush(pair("reinstalled"), subscription("https://relay.test/x"))
                assertEquals(listOf("reinstalled"), auth.devices().filter { it.push != null }.map { it.name })
                assertEquals(listOf(false, true), auth.paired(phone).map { it.push })
                auth.setPush(phone, null)
                assertEquals(1, auth.pushSubscriptions().size)
            }
        }

        test("clipping preserves action routing") {
            with(it) {
                val bytes = Notification("Approval", "字".repeat(10_000), AgentId("agent"), SessionId("session"), true, PushKind.Approval, InteractionId("approval")).message("server")
                assertTrue(bytes.size <= MAX_PUSH_BYTES)
                val message = ProtocolJson.decodeFromString(PushMessage.serializer(), bytes.decodeToString())
                assertEquals(PushKind.Approval, message.kind)
                assertEquals(InteractionId("approval"), message.approvalId)
                assertEquals("server", message.serverId)
                assertEquals(AgentId("agent"), message.agentId)
                assertEquals(SessionId("session"), message.sessionId)
            }
        }

        test("long bodies are clipped to fit a push") {
            with(it) {
                val bytes = Notification("t", "x".repeat(10_000)).message()
                assertTrue(bytes.size <= MAX_PUSH_BYTES)
                assertTrue(ProtocolJson.decodeFromString(PushMessage.serializer(), bytes.decodeToString()).body.endsWith("…"))
            }
        }
    }
}
