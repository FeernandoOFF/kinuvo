package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.tools.ShowHtmlTool
import kinuvo.protocol.approval.Risk
import kotlinx.serialization.json.*
import kotlin.test.*

private class ShowHtmlToolTestFixture {
    val tool = ShowHtmlTool()
}

val ShowHtmlToolTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ShowHtmlToolTestFixture() } asContextForEach {
        test("accepts documents and fragments", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    for (html in listOf("<p>Hello</p>", "<!doctype html><html><body>Hello</body></html>")) {
                        assertEquals("Shown to the user.", tool.execute(buildJsonObject { put("html", html); put("data", buildJsonObject { put("x", 1) }) }))
                    }
                    assertEquals(Risk.Low, tool.risk)
                }
            }
        }

        test("rejects invalid or oversized arguments", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    for (args in listOf("{}", """{"html":"  "}""", """{"html":5}""", """{"html":"Hi","data":[]}""", """{"html":"Hi","title":4}""")) {
                        assertFailsWith<IllegalArgumentException> { tool.execute(Json.parseToJsonElement(args).jsonObject) }
                    }
                    assertFailsWith<IllegalArgumentException> { tool.execute(buildJsonObject { put("html", "é".repeat(300000)) }) }
                }
            }
        }
    }
}
