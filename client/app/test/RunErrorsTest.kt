package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.session.runError
import kotlin.test.assertEquals
import kotlin.test.assertNull

val RunErrorsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("offline names the host") {
                val e = runError("""Error from client: codex
        Message: Exception in http request: Error Domain=NSURLErrorDomain Code=-1009 "The Internet connection appears to be offline." NSErrorFailingURLKey=https://api.openai.com/v1/responses""")
                assertEquals("Couldn't reach api.openai.com", e.title)
                assertEquals(true, e.details?.contains("-1009"))
    }

    test("rate limit") {
        assertEquals("the model provider is rate limiting requests", runError("HTTP 429 Too Many Requests").title)
    }

    test("short unknown stays as is") {
        val e = runError("Agent is busy")
        assertEquals("Agent is busy", e.title)
        assertNull(e.details)
    }
}
