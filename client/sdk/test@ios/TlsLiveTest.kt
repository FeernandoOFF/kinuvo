@file:OptIn(ExperimentalForeignApi::class)

package kinuvo.client

import kinuvo.testing.onlyIfEnv

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.get
import io.ktor.http.isSuccess
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import kinuvo.protocol.connection.PresenceParams
import kinuvo.protocol.device.DeviceOperations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.posix.getenv
import kotlin.test.assertTrue
import kotlin.test.assertEquals

val TlsLiveTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_TEST_TLS_ORIGIN", expected = null)) {
    test("https and secure web socket", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val origin = getenv("KINUVO_TEST_TLS_ORIGIN")?.toKString()?.trimEnd('/') ?: error("KINUVO_TEST_TLS_ORIGIN must be configured")
            require(origin.startsWith("https://"))
            withContext(Dispatchers.Default) {
                val client = httpClient { install(WebSockets) { maxFrameSize = MAX_FRAME_SIZE } }
                try {
                    withTimeout(15_000) {
                        assertTrue(client.get(origin).status.isSuccess())
                        client.connection("wss://${origin.removePrefix("https://")}/ws").close()
                    }
                } finally { client.close() }
            }
        }
    }

    test("Darwin delivers TLS SSE incrementally with headers and cancels all jobs", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val origin = getenv("KINUVO_TEST_TLS_ORIGIN")?.toKString()?.trimEnd('/') ?: error("TLS origin required")
            require(origin.startsWith("https://"))
            withContext(Dispatchers.Default) {
                val http = httpClient {}
                val transport = HttpTransport(origin, "sdk-tls-fixture", http)
                val received = CompletableDeferred<Unit>()
                val reader = async {
                    transport.connect(onEvent = { event ->
                        when (event.name) {
                            "fixture.headers" -> {
                                assertEquals("Bearer sdk-tls-fixture", event.payload.jsonObject["authorization"]?.jsonPrimitive?.content)
                                assertEquals("text/event-stream", event.payload.jsonObject["accept"]?.jsonPrimitive?.content)
                                transport.call(DeviceOperations.Presence, PresenceParams(true), requestId = "tls-request")
                            }
                            "fixture.released" -> received.complete(Unit)
                        }
                    })
                }
                try {
                    withTimeout(15_000) { received.await() }
                    assertTrue(reader.isActive)
                    reader.cancelAndJoin()
                    assertEquals(null, transport.connectedStream.value)
                } finally {
                    transport.dispose()
                    reader.cancelAndJoin()
                    http.close()
                    withTimeout(5_000) { http.coroutineContext[Job]!!.join() }
                    assertTrue(http.coroutineContext[Job]!!.children.none())
                }
            }
        }
    }

}
