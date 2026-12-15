@file:RealTime

package kinuvo.gateways.http

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeStringUtf8
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.connection.BootstrapParams
import kotlin.time.Duration.Companion.milliseconds
import kinuvo.protocol.runtime.BootstrapRuntime
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.GatewayLimits
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.StreamPosition
import kinuvo.testing.RealTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.JsonElement
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private fun OperationRuntime.withLimits(budget: GatewayLimits): OperationRuntime =
    object : OperationRuntime by this, BootstrapRuntime by (this as BootstrapRuntime) {
        override val limits = budget
    }

val GatewayLimitsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("active streams are bounded per credential and per Server including AG-UI") {
        val budgets = GatewayLimits(activeStreams = 2, activeStreamsPerCredential = 1)
        gateway(runtime = { it.withLimits(budgets) }) {
            val a = server.pairDevice("a")
            val b = server.pairDevice("b")
            val c = server.pairDevice("c")
            val first = stream(a)
            first.opened()
            assertEquals(HttpStatusCode.ServiceUnavailable, http.get("$url/events") { bearerAuth(a) }.status)
            val second = stream(b)
            second.opened()
            assertEquals(HttpStatusCode.ServiceUnavailable, http.get("$url/events") { bearerAuth(c) }.status)
            assertEquals(HttpStatusCode.ServiceUnavailable, http.post("$url/agui/agents/default/sessions/s1") {
                bearerAuth(c); setBody("""{"threadId":"s1","runId":"r1","messages":[],"tools":[],"context":[],"state":{}}""")
            }.status)
            first.job.cancelAndJoin()
            second.job.cancelAndJoin()
        }
    }

    test("retained streams are bounded per credential and per Server but can resume at capacity") {
        val budgets = GatewayLimits(activeStreams = 2, activeStreamsPerCredential = 1, retainedStreams = 2, retainedStreamsPerCredential = 1)
        gateway(runtime = { it.withLimits(budgets) }) {
            val streams = gateway.streams
            val a = Credential(server.pairDevice("a"))
            val b = Credential(server.pairDevice("b"))
            val c = Credential(server.pairDevice("c"))
            val first = assertNotNull(streams.attach(a, emptyList(), null))
            assertNull(streams.attach(a, emptyList(), null))
            val second = assertNotNull(streams.attach(b, emptyList(), null))
            streams.detach(first)
            streams.detach(second)
            assertNull(streams.attach(c, emptyList(), null))
            val resumed = assertNotNull(streams.attach(a, emptyList(), StreamPosition(first.stream.id, 0)))
            assertEquals(first.stream, resumed.stream)
            streams.detach(resumed)
            first.stream.close(null)
            first.stream.awaitClosed()
            val third = assertNotNull(streams.attach(c, emptyList(), null))
            streams.detach(third)
            assertNotNull(streams.attach(c, emptyList(), null, replace = third.stream.id))
            assertNull(streams[third.stream.id], "an explicit replacement retires the credential's detached stream")
        }
    }

    test("every POST route bounds the body before decoding") {
        gateway(runtime = { it.withLimits(GatewayLimits(bodyBytes = 64, bootstrapBytes = 64)) }) {
            val token = server.pairDevice()
            for (route in listOf("auth/device", "operations/agents.list", "device-calls/missing", "agui/agents/default/sessions/s1")) {
                assertEquals(HttpStatusCode.BadRequest, http.post("$url/$route") { bearerAuth(token); setBody(" ".repeat(65)) }.status, route)
            }
        }
    }

    test("a stalled bootstrap body times out and frees the anonymous budget") {
        val stall = CompletableDeferred<Unit>()
        gateway(runtime = { it.withLimits(GatewayLimits(concurrentPosts = 1, bootstrapReadTimeout = 300.milliseconds)) }) {
            try {
                val stalled = http.post("$url/auth/device") {
                    setBody(object : OutgoingContent.WriteChannelContent() {
                        override val contentLength = 100L
                        override suspend fun writeTo(channel: ByteWriteChannel) { channel.writeStringUtf8("{"); channel.flush(); stall.await() }
                    })
                }
                assertEquals(HttpStatusCode.RequestTimeout, stalled.status)
            } finally { stall.complete(Unit) }
            val response = http.post("$url/auth/device") { setBody(ProtocolJson.encodeToString(BootstrapParams.serializer(), BootstrapParams("phone", server.pairingCode))) }
            assertEquals(HttpStatusCode.OK, response.status)
        }
    }

    test("concurrent POSTs are bounded but voice cancel and Device answers retain capacity") {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gateway(runtime = { original ->
            object : OperationRuntime by original {
                override val limits = GatewayLimits(concurrentPosts = 1, reservedPosts = 1)
                override suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String?) =
                    if (operation == "agents.list") {
                        entered.complete(Unit)
                        release.await()
                        original.invoke(operation, params, credential, stream, request)
                    } else original.invoke(operation, params, credential, stream, request)
            }
        }) {
            val token = server.pairDevice()
            suspend fun awaitCapacity(reserved: Boolean) = within {
                var permit = gateway.admission.post(Credential(token), reserved)
                while (permit == null) {
                    delay(10)
                    permit = gateway.admission.post(Credential(token), reserved)
                }
                permit.detach()
            }
            val pending = scope.async { http.post("$url/operations/agents.list") { bearerAuth(token); setBody("{}") } }
            try {
                within { entered.await() }
                assertEquals(HttpStatusCode.ServiceUnavailable, http.post("$url/operations/agents.list") { bearerAuth(token); setBody("{}") }.status)
                assertEquals(HttpStatusCode.OK, http.post("$url/operations/voice.cancel") { bearerAuth(token); setBody("""{"requestId":"missing"}""") }.status)
                awaitCapacity(reserved = true)
                assertEquals(HttpStatusCode.NotFound, http.post("$url/device-calls/missing") { bearerAuth(token); setBody("""{"generation":1,"result":{}}""") }.status)
                // Another credential has its own budget.
                val other = server.pairDevice("other")
                assertEquals(HttpStatusCode.OK, http.post("$url/operations/voice.cancel") { bearerAuth(other); setBody("""{"requestId":"missing"}""") }.status)
            } finally { release.complete(Unit) }
            assertEquals(HttpStatusCode.OK, within { pending.await() }.status)
            awaitCapacity(reserved = false)
            assertEquals(HttpStatusCode.OK, http.post("$url/operations/agents.list") { bearerAuth(token); setBody("{}") }.status)
        }
    }
}
