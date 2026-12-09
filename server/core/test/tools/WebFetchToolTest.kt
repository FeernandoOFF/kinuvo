package kinuvo.server.tools

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals

val WebFetchToolTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("truncation keeps whole characters", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            val tool = WebFetchTool(HttpClient(MockEngine { respond("ab𐌲𐌿") }), maxChars = 3)
            assertEquals("HTTP 200\n\nab\n…[truncated]", tool.execute(buildJsonObject { put("url", "https://example.com") }))
        }
    }
}
