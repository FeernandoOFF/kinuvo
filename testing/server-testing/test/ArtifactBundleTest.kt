package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.Api
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.artifact.ArtifactBundle
import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.artifact.ArtifactFileRef
import kinuvo.protocol.artifact.ArtifactInfo
import kinuvo.protocol.artifact.ArtifactRef
import kinuvo.protocol.artifact.ArtifactSave
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.io.encoding.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val ArtifactBundleTest by testSuite(testConfig = TestConfig.testScope(false)) {
    val wasm = ByteArray(ArtifactBundle.CHUNK_BYTES + 100) { it.toByte() }

    test("a device lists and reads the files of a folder", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            TestServer.start().use { server ->
                withContext(Dispatchers.Default) {
                    val bundle = server.harness.artifacts.createBundle(AgentId("main"), null, "App", mapOf(
                        "index.html" to "<script src=app.js></script>".encodeToByteArray(),
                        "app.js" to "run()".encodeToByteArray(),
                        "wasm/m.wasm" to wasm,
                    ))
                    val single = server.harness.artifacts.create(AgentId("main"), null, "Page", "html", "<p/>")
                    val phone = server.client("phone").also { it.connect() }

                    val listed = phone.call(ArtifactOperations.List, Unit).associateBy { it.id }
                    assertTrue(listed.getValue(bundle.id).bundle)
                    assertFalse(listed.getValue(single.id).bundle)
                    assertEquals("<script src=app.js></script>", phone.call(ArtifactOperations.Get, ArtifactRef(bundle.id)).content)

                    val files = phone.call(ArtifactOperations.Files, ArtifactRef(bundle.id))
                    assertEquals("index.html", files.entry)
                    assertEquals(listOf("app.js", "index.html", "wasm/m.wasm"), files.files.map { it.path })
                    assertEquals("application/wasm", files.files.single { it.path == "wasm/m.wasm" }.mime)

                    val bytes = mutableListOf<Byte>()
                    while (bytes.size < wasm.size) {
                        val chunk = phone.call(ArtifactOperations.ReadFile, ArtifactFileRef(bundle.id, "wasm/m.wasm", bytes.size.toLong()))
                        assertEquals(wasm.size.toLong(), chunk.size)
                        bytes += Base64.decode(chunk.data).toList()
                    }
                    assertEquals(wasm.toList(), bytes)

                    assertEquals(listOf("index.html"), phone.call(ArtifactOperations.Files, ArtifactRef(single.id)).files.map { it.path })
                    assertFailsWith<Exception> { phone.call(ArtifactOperations.ReadFile, ArtifactFileRef(bundle.id, "../agents.json")) }

                    phone.call(ArtifactOperations.Save, ArtifactSave(bundle.id, "<p>edited</p>"))
                    assertEquals("<p>edited</p>", phone.call(ArtifactOperations.Get, ArtifactRef(bundle.id)).content)
                    assertEquals(listOf("app.js", "index.html", "wasm/m.wasm"), phone.call(ArtifactOperations.Files, ArtifactRef(bundle.id)).files.map { it.path })
                }
            }
        }
    }

    test("an older peer's artifact info reads as a single file") {
        val info = ProtocolJson.decodeFromString(ArtifactInfo.serializer(), """{"id":"a","title":"A","type":"html","agentId":"main","created":1,"updated":2,"unknown":true}""")
        assertFalse(info.bundle)
    }
}
