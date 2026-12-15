@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import androidx.lifecycle.ViewModelStore
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.navigation.Route
import kinuvo.app.session.SessionViewModel
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.agent.*
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.connection.ConnectResult
import kinuvo.protocol.connection.ConnectionOperations
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

val SessionDiscoveryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("composer opts in only when creating the session", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val frames = Channel<ServerEvent>(Channel.UNLIMITED)
            val sent = mutableListOf<SendParams>()
            val agent = AgentId("agent")
            val session = SessionId("session")
            val wire = object : ScriptRuntime(frames) {
                override suspend fun handle(frame: ScriptRequest) {
                    val payload = when (frame.method) {
                        ConnectionOperations.Connect.name -> ProtocolJson.encodeToJsonElement(ConnectResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))
                        AgentOperations.List.name -> ProtocolJson.encodeToJsonElement(AgentOperations.List.result, listOf(AgentInfo(agent, "Agent", "model")))
                        SessionOperations.Create.name, SessionOperations.Get.name -> ProtocolJson.encodeToJsonElement(SessionInfo(session, agent, "Chat"))
                        ChatOperations.Send.name -> {
                            sent += ProtocolJson.decodeFromJsonElement(ChatOperations.Send.params, frame.params)
                            ProtocolJson.encodeToJsonElement(SendResult(session, RunId("run"), sent.last().text))
                        }
                        else -> buildJsonObject {}
                    }
                    frame.complete(Outcome.Ok(payload))
                }
                override suspend fun close() { frames.close() }
            }
            val client = KinuvoClient("local:test", "test", transport = DirectTransport(wire, "", backgroundScoped = true, dispatcher = dispatcher), dispatcher = dispatcher)
            val reader = object : DeviceReader {
                override val kinds = emptyList<String>()
                override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                override fun read(requestJson: String, completion: (String) -> Unit) {}
            }
            val server = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
            val store = ViewModelStore()
            try {
                client.connect()
                server.open(client, "local:test")
                val composer = SessionViewModel(server.sessions, Route.Chat(agent))
                store.put("composer", composer)
                runCurrent()
                composer.send("hello")
                runCurrent()
                assertEquals(1, sent.size)
                assertTrue(sent.single().discovery)
                composer.send("next")
                runCurrent()
                assertEquals(2, sent.size)
                assertFalse(sent.last().discovery)
                val existing = SessionViewModel(server.sessions, Route.Chat(agent, session))
                store.put("existing", existing)
                runCurrent()
                existing.send("existing")
                runCurrent()
                assertEquals(3, sent.size)
                assertFalse(sent.last().discovery)
                val speech = SessionViewModel(server.sessions, Route.Chat(agent))
                store.put("speech", speech)
                runCurrent()
                speech.send("spoken", true)
                runCurrent()
                assertEquals(4, sent.size)
                assertTrue(sent.last().voice)
                assertFalse(sent.last().discovery)
                val image = AttachmentData(Attachment("image:1", "chart.png", "image/png", 3), "AAAA")
                existing.previewImage(image)
                runCurrent()
                assertEquals("image:1", existing.state.value.preview)
                assertEquals(image, existing.state.value.downloads["image:1"])
            } finally { store.clear(); server.close(); client.close(); Dispatchers.resetMain() }
        }
    }
}
