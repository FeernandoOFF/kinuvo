// Real loopback sockets: Ktor's test engine hands a response to its client only once it completes, so it can't carry a live SSE stream.
@file:RealTime

package kinuvo.gateways.http

import kinuvo.protocol.agent.AgentOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.DeviceToolResult
import kinuvo.protocol.device.DeviceToolStatus
import kinuvo.protocol.device.DeviceToolsParams
import kinuvo.protocol.runtime.DeviceCall
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.StreamEvents
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionUpdate
import kinuvo.protocol.session.SubscribeParams
import kinuvo.server.plugin.RunContext
import kinuvo.testing.RealTime
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private suspend fun RawStream.update(): SessionUpdate {
    val event = event()
    assertEquals(SessionOperations.Updates.name, event.name)
    return ProtocolJson.decodeFromJsonElement(SessionUpdate.serializer(), event.payload)
}

/** Reads updates until the run finishes; true when its start was among them. */
private suspend fun RawStream.followRun(): Boolean = within {
    var started = false
    while (true) {
        val change = update().change
        val run = (change as? SessionChange.Run)?.event ?: (change as? SessionChange.Continued)?.run?.lastOrNull()?.event
        if (run is AgUiEvent.RunStarted || (change as? SessionChange.Continued)?.run?.any { it.event is AgUiEvent.RunStarted } == true) started = true
        if (run is AgUiEvent.RunFinished) return@within started
    }
    @Suppress("UNREACHABLE_CODE") false
}

val GatewayRunsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a stream subscribed to a Session follows a live run end to end") {
        gateway {
            val token = server.pairDevice("manager")
            val session = transport(token).call(SessionOperations.Create, AgentRef(Default))
            val events = stream(token)
            val id = events.opened().stream
            assertEquals(WireErrorCode.InvalidParams, post(SessionOperations.Subscribe, SubscribeParams(Default, session.id), token, null)?.code, "a subscription names its stream")
            assertNull(post(SessionOperations.Subscribe, SubscribeParams(Default, session.id), token, id))
            assertIs<SessionChange.Snapshot>(events.update().change)
            assertNull(post(ChatOperations.Send, SendParams(Default, session.id, "Hello"), token, id))
            assertTrue(events.followRun(), "the run's start and finish arrive on the stream")
        }
    }

    test("a dropped connection replays the run it missed; a new stream catches up by subscribing again") {
        gateway(StreamLimits(heartbeat = 100.milliseconds)) {
            val token = server.pairDevice("manager")
            val watcher = stream(server.pairDevice("observer"), DeviceOperations.DevicesChanged.name)
            watcher.opened()
            val session = transport(token).call(SessionOperations.Create, AgentRef(Default))
            val first = stream(token)
            val opened = first.opened()
            assertNull(post(SessionOperations.Subscribe, SubscribeParams(Default, session.id), token, opened.stream))
            first.update()
            val seen = first.lastId
            first.job.cancelAndJoin()
            until(watcher) { !paired(token).single { it.current }.connected }
            assertNull(post(ChatOperations.Send, SendParams(Default, session.id, "Hello"), token, opened.stream))

            val resumed = stream(token, last = seen)
            assertEquals(opened.copy(resumed = true), resumed.opened())
            assertTrue(resumed.followRun(), "the missed run replays without subscribing again")
            resumed.job.cancelAndJoin()
            until(watcher) { !paired(token).single { it.current }.connected }

            val reset = stream(token, AgentOperations.AgentsChanged.name, last = resumed.lastId)
            val reopened = reset.opened()
            assertTrue(!reopened.resumed && reopened.stream != opened.stream)
            assertNull(post(SessionOperations.Subscribe, SubscribeParams(Default, session.id, after = 0), token, reopened.stream))
            val catchUp = reset.update().change
            assertTrue(catchUp is SessionChange.Snapshot || catchUp is SessionChange.Continued, "re-subscribing catches up from the last applied position: $catchUp")
        }
    }

    test("a Device call goes out on the Device's elected stream and its answer completes the tool call") {
        gateway {
            server.pairDevice("manager")
            val phone = server.pairDevice("phone")
            val phoneId = server.auth.devices().single { it.name == "phone" }.id
            val events = stream(phone)
            val id = events.opened().stream
            assertNull(post(DeviceOperations.Tools, DeviceToolsParams(setOf(DeviceToolKind.Contacts)), phone, id))

            val agent = server.harness.store.agents().single { it.id == Default }
            val session = server.harness.newSession(agent)
            val tool = server.harness.devices.prepare(RunContext(agent, session.id), activate = true).tools.single { it.descriptor.name == "contacts_lookup" }
            val result = scope.async { tool.execute(buildJsonObject { put("query", "Ada") }, "call") }
            val call = ProtocolJson.decodeFromString(DeviceCall.serializer(), events.next(StreamEvents.DeviceCall).data)
            assertEquals("device.read", call.operation)

            suspend fun answer(stream: String) = http.post("$url/device-calls/${call.id}") {
                bearerAuth(phone)
                header(StreamEvents.StreamHeader, stream)
                setBody(ProtocolJson.encodeToString(DeviceCallAnswer.serializer(), DeviceCallAnswer(call.generation,
                    ProtocolJson.encodeToJsonElement(DeviceToolResult.serializer(), DeviceToolResult(DeviceToolStatus.Ready)))))
            }.status
            assertEquals(HttpStatusCode.Forbidden, answer("another-stream"))
            assertEquals(HttpStatusCode.OK, answer(id))
            val read = ProtocolJson.decodeFromString(DeviceToolResult.serializer(), within { result.await() })
            assertEquals(DeviceToolStatus.Ready, read.status)
            assertEquals(phoneId, read.deviceId)
            assertEquals(HttpStatusCode.NotFound, answer(id), "only the first answer counts")
        }
    }
}
