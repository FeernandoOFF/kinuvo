package kinuvo.server.tools

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.AgentDoc
import kinuvo.server.TestHome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private class MemoryToolTestFixture {
    val home = TestHome()
    val agent = home.agent
    val tool = MemoryTool(agent, home.docs, userCap = 60)
    suspend fun doc(doc: AgentDoc) = home.docs.read(agent.id, doc)

    suspend fun call(vararg pairs: Pair<String, String>) =
        tool.execute(buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } })
}

val MemoryToolTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { MemoryToolTestFixture() } asContextForEach {
        test("add replace remove", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    call("action" to "add", "target" to "memory", "content" to "User likes tea")
                    call("action" to "add", "target" to "memory", "content" to "Project is\nHarness")
                    call("action" to "replace", "target" to "memory", "old_text" to "tea", "content" to "User likes coffee")
                    assertEquals("- User likes coffee\n- Project is Harness\n", doc(AgentDoc.Memory))

                    call("action" to "remove", "target" to "memory", "old_text" to "Harness")
                    assertEquals("- User likes coffee\n", doc(AgentDoc.Memory))
                }
            }
        }

        test("adding an existing entry keeps one", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    call("action" to "add", "target" to "user", "content" to "Likes tea")
                    call("action" to "add", "target" to "user", "content" to "likes TEA")
                    assertEquals("- Likes tea\n", doc(AgentDoc.UserNotes))
                }
            }
        }

        test("batch is atomic and checks only the final size", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    call("action" to "add", "target" to "user", "content" to "x".repeat(40))
                    tool.execute(Json.parseToJsonElement("""{"target":"user","operations":[
                        {"action":"add","content":"New preference"},{"action":"remove","old_text":"xxxx"}
                    ]}""").jsonObject)
                    assertEquals("- New preference\n", doc(AgentDoc.UserNotes))
                    for (failure in listOf("""{"action":"remove","old_text":"missing"}""", """{"action":"add","content":"${"x".repeat(60)}"}""")) {
                        assertFailsWith<IllegalArgumentException> {
                            tool.execute(Json.parseToJsonElement("""{"target":"user","operations":[
                                {"action":"replace","old_text":"New preference","content":"Changed"},$failure
                            ]}""").jsonObject)
                        }
                        assertEquals("- New preference\n", doc(AgentDoc.UserNotes))
                    }
                }
            }
        }

        test("rejects ambiguous match and over cap", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    call("action" to "add", "target" to "user", "content" to "Name: Sam")
                    call("action" to "add", "target" to "user", "content" to "Name of dog: Rex")
                    assertFailsWith<IllegalArgumentException> { call("action" to "remove", "target" to "user", "old_text" to "Name") }
                    assertFailsWith<IllegalArgumentException> {
                        call("action" to "add", "target" to "user", "content" to "x".repeat(60))
                    }
                    assertEquals("- Name: Sam\n- Name of dog: Rex\n", doc(AgentDoc.UserNotes))
                }
            }
        }
    }
}
