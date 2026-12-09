package kinuvo.providers.codex

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*
import kinuvo.protocol.model.ModelInfo

private class CodexModelsTestFixture {
    val catalog = """{"models":[
        {"slug":"dynamic","display_name":"Dynamic model","supported_reasoning_levels":[{"effort":"low"},{"effort":"high"}],"default_reasoning_level":"low","context_window":1234,"input_modalities":["text","image"],"visibility":"list"},
        {"slug":"hidden","visibility":"hide"},
        {"slug":"new-model","supported_reasoning_levels":[]}
    ]}"""
}

val CodexModelsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { CodexModelsTestFixture() } asContextForEach {
        test("plan catalog only lists visible models without image generation") {
            with(it) {
                val models = parseCodexModels("""{"models":[{"slug":"gpt-5.4","visibility":"list","output_modalities":["text","image"]},{"slug":"unlisted"},{"slug":"hidden","visibility":"hide"}]}""", chatGptPlan = true)
                assertEquals(listOf("gpt-5.4"), models.map { it.id })
                assertEquals(listOf("text"), models.single().output)
            }
        }

        test("file support does not require a file modality") {
            with(it) {
                val vision = responsesFileTypes(ModelInfo("vision", input = listOf("text", "image")))
                val text = responsesFileTypes(ModelInfo("text", input = listOf("text")))
                assertTrue("application/pdf" in vision)
                assertFalse("application/pdf" in text)
                assertTrue("application/vnd.openxmlformats-officedocument.wordprocessingml.document" in text)
                assertTrue(responsesFileTypes(null).isEmpty())
            }
        }

        test("discovers without a hardcoded model list") {
            with(it) {
                val client = HttpClient(MockEngine { request ->
                    assertEquals("models", request.url.encodedPath.substringAfterLast('/'))
                    assertNotNull(request.url.parameters["client_version"])
                    respond(catalog, headers = headersOf(HttpHeaders.ContentType, "application/json"))
                })
                try {
                    val models = discoverCodexModels(client)
                    assertEquals(listOf("dynamic", "new-model"), models.map { it.id })
                    assertEquals(listOf("low", "high"), models.first().reasoning)
                    assertEquals("low", models.first().defaultReasoning)
                    assertEquals(listOf("text", "image"), models.first().input)
                    assertEquals(emptyList(), models.last().reasoning)
                } finally { client.close() }
            }
        }
    }
}
