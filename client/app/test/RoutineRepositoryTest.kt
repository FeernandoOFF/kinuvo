@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.device.DeviceOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

val RoutineRepositoryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("failed load can retry and timeout stops loading", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val frames = Channel<ServerEvent>(Channel.UNLIMITED)
            var failure = true
            var refusal = WireError(WireErrorCode.Forbidden, "This action requires management access", buildJsonObject { put("reason", WireErrorReason.Management) })
            var drop = false
            val transport = object : ScriptRuntime(frames) {
                override suspend fun handle(request: ScriptRequest) {
                    if (request.method == ConnectionOperations.Connect.name) {
                        request.complete(Outcome.Ok(ProtocolJson.encodeToJsonElement(ConnectResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))))
                    } else if (request.method == DeviceOperations.Presence.name) {
                        request.complete(Outcome.Ok(buildJsonObject {}))
                    } else if (!drop) {
                        request.complete(if (failure) Outcome.Failed(refusal) else Outcome.Ok(JsonArray(emptyList())))
                    }
                }
                override suspend fun close() { frames.close() }
            }
            val client = KinuvoClient("local:test", "test", transport = DirectTransport(transport, "", backgroundScoped = true, dispatcher = StandardTestDispatcher(testScheduler)), dispatcher = StandardTestDispatcher(testScheduler))
            val reader = object : DeviceReader {
                override val kinds = emptyList<String>()
                override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                override fun read(requestJson: String, completion: (String) -> Unit) {}
            }
            val server = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
            try {
                client.connect()
                server.open(client, "local:test")
                server.routines.load(AgentId("devops"))
                runCurrent()
                assertEquals("This action requires management access", server.routines.errors.value[AgentId("devops")])
                assertNull(server.routines.state.value[AgentId("devops")])
                refusal = WireError(WireErrorCode.Forbidden, "Agent is not exposed")
                server.routines.load(AgentId("devops"))
                runCurrent()
                assertEquals("Agent is not exposed", server.routines.errors.value[AgentId("devops")])
                failure = false
                server.routines.load(AgentId("devops"))
                runCurrent()
                assertNull(server.routines.errors.value[AgentId("devops")])
                assertEquals(emptyList(), server.routines.state.value[AgentId("devops")])
                drop = true
                server.routines.load(AgentId("devops"))
                advanceTimeBy(15_001)
                runCurrent()
                assertTrue(server.routines.errors.value.getValue(AgentId("devops")).contains("too long"))
                server.close()
                assertTrue(server.routines.errors.value.isEmpty())
            } finally {
                val serverJob = server.scope.coroutineContext.job
                server.close()
                serverJob.join()
                Dispatchers.resetMain()
            }
        }
    }
}
