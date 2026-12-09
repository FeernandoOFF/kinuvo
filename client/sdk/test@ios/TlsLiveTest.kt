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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import platform.posix.getenv
import kotlin.test.assertTrue

val TlsLiveTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_TEST_TLS_ORIGIN", expected = null)) {
    test("https and secure web socket", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
                val origin = getenv("KINUVO_TEST_TLS_ORIGIN")?.toKString()?.trimEnd('/') ?: error("KINUVO_TEST_TLS_ORIGIN must be configured")
                require(origin.startsWith("https://"))
                println("Checking HTTPS and secure WebSockets at $origin")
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
    }
}
