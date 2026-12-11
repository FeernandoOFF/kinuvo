package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.client.KinuvoError
import kinuvo.client.request
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.artifact.ArtifactFileRef
import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.artifact.ArtifactRef
import kinuvo.protocol.artifact.ArtifactSave
import kinuvo.protocol.artifact.ArtifactStateSet
import kinuvo.server.artifacts.Artifacts
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.assertEquals

val ArtifactErrorsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("declared artifact errors reach the client with their code and message") {
        runBlocking<Unit> {
            TestServer.start().use { server ->
                val page = server.harness.artifacts.create(AgentId("main"), null, "Page", "html", "<p/>")
                val client = server.client("phone").also { it.connect() }
                val missing = KinuvoError.NotFound("No artifact 'nope'")
                assertEquals(missing, client.request(ArtifactOperations.Get, ArtifactRef("nope")).leftOrNull())
                assertEquals(missing, client.request(ArtifactOperations.Files, ArtifactRef("nope")).leftOrNull())
                assertEquals(missing, client.request(ArtifactOperations.ReadFile, ArtifactFileRef("nope", "index.html")).leftOrNull())
                assertEquals(missing, client.request(ArtifactOperations.Save, ArtifactSave("nope", "x")).leftOrNull())
                assertEquals(missing, client.request(ArtifactOperations.Delete, ArtifactRef("nope")).leftOrNull())
                assertEquals(missing, client.request(ArtifactOperations.WatchState, ArtifactRef("nope")).leftOrNull())
                assertEquals(KinuvoError.NotFound("No file 'other.js' in '${page.id}'"), client.request(ArtifactOperations.ReadFile, ArtifactFileRef(page.id, "other.js")).leftOrNull())
                val notWatching = client.request(ArtifactOperations.SetState, ArtifactStateSet(page.id, JsonPrimitive(1))).leftOrNull()
                assertEquals(KinuvoError.Conflict("Watch the artifact's state before setting it"), notWatching)
                assertEquals(WireErrorCode.InvalidParams, client.request(ArtifactOperations.Save, ArtifactSave(page.id, "x".repeat(Artifacts.MAX_CHARS + 1))).leftOrNull()?.code)
                client.call(ArtifactOperations.Delete, ArtifactRef(page.id))
                assertEquals(KinuvoError.NotFound("No artifact '${page.id}'"), client.request(ArtifactOperations.Delete, ArtifactRef(page.id)).leftOrNull())
            }
        }
    }
}
