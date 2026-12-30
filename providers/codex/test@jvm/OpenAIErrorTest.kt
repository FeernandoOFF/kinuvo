package kinuvo.providers.codex

import ai.koog.http.client.KoogHttpClientException
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.AgentConfig
import kotlin.test.assertEquals

val OpenAIErrorTest by testSuite {
    fun message(body: String?) = friendly(AgentConfig(), KoogHttpClientException("test", 400, body)).message

    test("a failed request says why the API refused it") {
        assertEquals("Codex request failed (400): The model is not supported", message("""{"detail":"The model is not supported"}"""))
        assertEquals("Codex request failed (400): Unknown model", message("""{"error":{"message":"Unknown model"}}"""))
    }

    test("an unreadable error body falls back to the status") {
        for (body in listOf(null, "<html>", """{"detail":[{"loc":[]}]}""")) assertEquals(true, message(body)?.startsWith("Codex request failed (400)"), body)
    }
}
