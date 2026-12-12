package kinuvo.server.artifacts

import kotlin.random.Random

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.TestHome
import kinuvo.server.store.FileArtifacts
import kinuvo.server.plugin.isFile
import kinuvo.protocol.artifact.ArtifactChange
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class ArtifactsTestFixture {
    val home = TestHome()
    var now = 1L
    val artifacts = Artifacts(FileArtifacts(home.files.artifacts), Random(0)) { now++ }
    val workspace = mapOf("out/chart.html" to "<svg/>")
    val tool = ArtifactTool(home.agent, SessionId("s1"), artifacts, object : WorkspaceFiles {
        override suspend fun text(path: String) = workspace[path] ?: error("missing $path")
        override suspend fun bytes(path: String, maxBytes: Int) = text(path).encodeToByteArray()
        override suspend fun list(path: String, limit: Int) = emptyList<String>()
    })

    suspend fun call(vararg args: Pair<String, String>) = tool.execute(JsonObject(args.associate { (k, v) -> k to JsonPrimitive(v) }))

    fun board(id: String, w: Int = 100, h: Int = 200) = """{"id":"$id","width":$w,"height":$h,"html":"<p>$id</p>"}"""
}

val ArtifactsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ArtifactsTestFixture() } asContextForEach {
        test("create update and delete keep only the latest", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val changes = mutableListOf<ArtifactChange>()
                    artifacts.onChange { changes += it }
                    val saved = Json.parseToJsonElement(call("action" to "create", "title" to "Lisbon Plan!", "type" to "md", "content" to "# Day 1")).jsonObject
                    val id = saved.getValue("id").jsonPrimitive.content
                    assertTrue(id.startsWith("lisbon-plan-"))
                    assertTrue(Path(home.files.artifacts, "$id.md").isFile())

                    call("action" to "update", "id" to id, "old" to "Day 1", "new" to "Day one")
                    assertEquals("# Day one", artifacts.raised.get(id).content)
                    assertFailsWith<IllegalArgumentException> { call("action" to "update", "id" to id, "old" to "missing", "new" to "x") }
                    call("action" to "update", "id" to id, "title" to "Lisbon", "content" to "fresh")
                    assertEquals("fresh" to "Lisbon", artifacts.raised.get(id).let { it.content to it.info.title })
                    assertEquals(1L, artifacts.raised.get(id).info.created)

                    assertTrue(id in call("action" to "list"))
                    artifacts.raised.delete(id)
                    assertEquals(emptyList(), artifacts.list())
                    assertEquals(listOf(id, id, id, id), changes.map { it.id })
                    assertNull(changes.last().info)
                }
            }
        }

        test("user edit keeps the agent and session", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val created = artifacts.create(AgentId("main"), SessionId("s1"), "Page", "html", "<p>a</p>")
                    val edited = artifacts.raised.replace(created.id, "<p>b</p>")
                    assertEquals("<p>b</p>", artifacts.raised.get(created.id).content)
                    assertEquals(created.copy(updated = edited.updated), edited)
                    assertTrue(edited.updated > created.updated)
                    assertFailsWith<IllegalArgumentException> { artifacts.raised.replace(created.id, "x".repeat(Artifacts.MAX_CHARS + 1)) }
                    assertFailsWith<IllegalStateException> { artifacts.raised.replace("nope", "x") }
                }
            }
        }

        test("copies from the workspace and checks types and ids", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val id = Json.parseToJsonElement(call("action" to "create", "title" to "Chart", "from_path" to "out/chart.html")).jsonObject.getValue("id").jsonPrimitive.content
                    assertEquals("html" to "<svg/>", artifacts.raised.get(id).let { it.info.type to it.content })
                    assertFailsWith<IllegalArgumentException> { call("action" to "create", "title" to "X", "type" to "exe", "content" to "x") }
                    val padded = call("action" to "create", "id" to "", "title" to "Padded", "type" to "", "content" to "", "from_path" to "out/chart.html", "old" to "", "new" to "")
                    assertEquals("<svg/>", artifacts.raised.get(Json.parseToJsonElement(padded).jsonObject.getValue("id").jsonPrimitive.content).content)
                    assertFailsWith<IllegalStateException> { call("action" to "create", "title" to "Empty", "type" to "html", "content" to "") }
                    assertFailsWith<IllegalStateException> { artifacts.raised.get("../agents") }
                }
            }
        }

        test("json content keeps its own file", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val id = artifacts.create(AgentId("main"), null, "Data", "json", """{"answer":42}""").id
                    assertEquals("""{"answer":42}""", artifacts.raised.get(id).content)
                    assertEquals(listOf(id), artifacts.list().map { it.id })
                    artifacts.raised.delete(id)
                    assertEquals(emptyList(), artifacts.list())
                }
            }
        }

        test("designs are validated when saved", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val created = artifacts.create(AgentId("main"), null, "D", "design", """{"artboards":[${board("a")},${board("b")}]}""")
                    assertFailsWith<IllegalArgumentException> { artifacts.create(AgentId("main"), null, "D", "design", "not json") }
                    assertFailsWith<IllegalArgumentException> { artifacts.create(AgentId("main"), null, "D", "design", """{"artboards":[${board("a")},${board("a")}]}""") }
                    assertFailsWith<IllegalArgumentException> { artifacts.create(AgentId("main"), null, "D", "design", """{"artboards":[${board(" ")}]}""") }
                    assertFailsWith<IllegalArgumentException> { artifacts.create(AgentId("main"), null, "D", "design", """{"artboards":[${board("a", 0)}]}""") }
                    assertFailsWith<IllegalArgumentException> { artifacts.create(AgentId("main"), null, "D", "design", """{"artboards":[${board("a", 10, 10001)}]}""") }
                    assertFailsWith<IllegalArgumentException> { artifacts.raised.replace(created.id, """{"artboards":[{"id":"x"}]}""") }
                    assertFailsWith<IllegalArgumentException> { artifacts.raised.replace(created.id, """{"artboards":[{"id":"a","x":2000000,"html":"x"}]}""") }
                    artifacts.raised.replace(created.id, """{"artboards":[{"id":"a","x":-40,"y":12,"html":"x"}]}""")
                    assertEquals(-40, Artifacts.parseDesign(artifacts.raised.get(created.id).content).artboards.single().x)
                    artifacts.raised.replace(created.id, """{"artboards":[]}""")
                }
            }
        }

        test("artboard set upserts and removes", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val changes = mutableListOf<ArtifactChange>()
                    artifacts.onChange { changes += it }
                    val id = artifacts.create(AgentId("main"), null, "D", "design", """{"artboards":[${board("a")}]}""").id
                    call("action" to "artboard_set", "id" to id, "artboard" to "b", "html" to "<p>new</p>")
                    call("action" to "artboard_set", "id" to id, "artboard" to "a", "name" to "Home", "width" to "320")
                    val boards = Artifacts.parseDesign(artifacts.raised.get(id).content).artboards
                    assertEquals(listOf("a", "b"), boards.map { it.id })
                    assertEquals(Triple("Home", 320, 200), boards[0].let { Triple(it.name, it.width, it.height) })
                    assertEquals("<p>a</p>", boards[0].html)
                    assertEquals(listOf("b", 390, 844, "<p>new</p>"), boards[1].let { listOf(it.name, it.width, it.height, it.html) })
                    assertFailsWith<IllegalArgumentException> { call("action" to "artboard_set", "id" to id, "artboard" to "c") }
                    assertFailsWith<IllegalArgumentException> { call("action" to "artboard_set", "id" to id, "artboard" to "a", "height" to "0") }
                    call("action" to "artboard_remove", "id" to id, "artboard" to "a")
                    assertEquals(listOf("b"), Artifacts.parseDesign(artifacts.raised.get(id).content).artboards.map { it.id })
                    assertFailsWith<IllegalArgumentException> { call("action" to "artboard_remove", "id" to id, "artboard" to "zzz") }
                    assertEquals(4, changes.size)
                }
            }
        }
    }
}
