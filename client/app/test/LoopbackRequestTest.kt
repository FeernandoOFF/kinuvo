package kinuvo.app.connection

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.test.*

val LoopbackRequestTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("path only for bare get") {
        assertEquals("/auth/callback?state=s", loopbackRequestPath("GET /auth/callback?state=s HTTP/1.1"))
        assertNull(loopbackRequestPath("POST /auth/callback HTTP/1.1"))
        assertNull(loopbackRequestPath(""))
        assertNull(loopbackRequestPath("GET /auth/callback"))
        assertNull(loopbackRequestPath("GET http://example.com/auth/callback HTTP/1.1"))
        assertNull(loopbackRequestPath("GET //example.com/auth/callback HTTP/1.1"))
        assertNull(loopbackRequestPath("GET /auth/callback#ignored HTTP/1.1"))
    }

    for ((name, path, callback, state, expected) in listOf(
        listOf("matching callback", "/auth/callback?state=expected", "http://127.0.0.1:1/auth/callback?state=expected&code=ok", "expected", "true"),
        listOf("wrong state", "/auth/callback?state=wrong", "http://127.0.0.1:1/auth/callback?state=wrong", "expected", "false"),
        listOf("wrong path", "/other?state=expected", "http://127.0.0.1:1/other?state=expected", "expected", "false"),
        listOf("missing state", "/auth/callback?code=ok", "http://127.0.0.1:1/auth/callback?code=ok", null, "false"),
    )) {
        test("validates $name") { assertEquals(expected.toBoolean(), loopbackMatchesState(path!!, callback!!, state)) }
    }

    for (body in listOf("hi", "é")) {
        test("frames response and counts UTF-8 bytes for $body") {
            val response = loopbackHttpResponse(ok = true, page = body, contentType = "text/html")
            assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"))
            assertTrue(response.contains("Content-Type: text/html\r\n"))
            assertTrue(response.contains("Content-Length: ${body.encodeToByteArray().size}\r\n"))
            assertTrue(response.endsWith("\r\n\r\n$body"))
            assertTrue(loopbackHttpResponse(ok = false, page = "no").startsWith("HTTP/1.1 400 Bad Request\r\n"))
        }
    }
}
