package kinuvo.plugins.firecrawl

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.plugin.PluginHttpRequest
import kinuvo.protocol.plugin.PluginHttpResponse
import kinuvo.server.plugin.SearchRegion
import kinuvo.server.plugin.WebResult
import kinuvo.server.plugin.format2.*
import kotlinx.serialization.json.*
import kotlin.test.*

private class FirecrawlTestFixture {
    val plugin = FirecrawlPlugin()
    val requests = mutableListOf<PluginHttpRequest>()
    var reply = ""
    var status = 200
    var key: String? = "secret"
    val call = Call { message ->
        when (val payload = message.payload) {
            is HttpCall -> { requests += payload.request; message.result(HttpResult(PluginHttpResponse(status, emptyMap(), reply))) }
            is SecretCall -> message.result(SecretValue(key.takeIf { payload.name == "apiKey" }))
            else -> message.failure(Refused(message.target))
        }
    }
    val body get() = Json.parseToJsonElement(requests.last().body!!).jsonObject

    suspend fun send(payload: Message): Message {
        val answer = plugin.handle(Envelope(1, Envelope.Kind.Call, Envelope.service("firecrawl"), payload), call)
        if (answer.kind == Envelope.Kind.Failure) throw IllegalStateException((answer.payload as Failure).message)
        return answer.payload
    }

    suspend fun search(query: String, limit: Int, news: Boolean = false, region: SearchRegion? = null, settings: Map<String, String> = emptyMap()) =
        (send(Search(query, limit, news, region, settings)) as SearchResults).results
}

val FirecrawlTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { FirecrawlTestFixture() } asContextForEach {
        test("sends derived region and settings override it", testConfig = TestConfig.testScope(true)) {
            with(it) {
                reply = """{"success":true,"data":{"web":[]}}"""
                val region = SearchRegion("IE", "Dublin,Ireland")
                search("doctor", 3, region = region)
                assertEquals("IE", body["country"]?.jsonPrimitive?.content)
                assertEquals("Dublin,Ireland", body["location"]?.jsonPrimitive?.content)
                search("doctor", 3, region = region, settings = mapOf("country" to "MX", "location" to "Mexico City,Mexico"))
                assertEquals("MX", body["country"]?.jsonPrimitive?.content)
                assertEquals("Mexico City,Mexico", body["location"]?.jsonPrimitive?.content)
            }
        }

        test("searches the web and news", testConfig = TestConfig.testScope(true)) {
            with(it) {
                reply = """{"success":true,"data":{"web":[{"title":"Kotlin","url":"https://kotlinlang.org","description":"A language"}]}}"""
                assertEquals(listOf(WebResult("Kotlin", "https://kotlinlang.org", "A language")), search("kotlin", 3))
                val request = requests.last()
                assertEquals(Triple("url", listOf("v2", "search"), "POST"), Triple(request.network, request.path, request.method))
                assertEquals("Bearer secret", request.headers["Authorization"])
                assertEquals("""{"query":"kotlin","limit":3,"sources":["web"]}""", body.toString())

                reply = """{"success":true,"data":{"news":[{"title":"KotlinConf","url":"https://n.example","snippet":"Talks","date":"2 days ago"}]}}"""
                assertEquals("KotlinConf" to "2 days ago", search("kotlinconf", 5, news = true).single().let { it.title to it.date })
            }
        }

        test("reads pages as markdown", testConfig = TestConfig.testScope(true)) {
            with(it) {
                reply = """{"success":true,"data":{"markdown":"Hello","metadata":{"title":"Home","statusCode":200}}}"""
                assertEquals(Page("HTTP 200\n\n# Home\n\nHello"), send(ReadPage("https://example.org")))
                assertEquals(listOf("v2", "scrape"), requests.last().path)
            }
        }

        test("reports errors and missing keys", testConfig = TestConfig.testScope(true)) {
            with(it) {
                status = 402
                reply = """{"success":false,"error":"Insufficient credits"}"""
                assertEquals("Firecrawl search failed (HTTP 402): Insufficient credits", assertFailsWith<IllegalStateException> { search("x", 1) }.message)
                key = null
                assertEquals("Set an API key", assertFailsWith<IllegalStateException> { search("x", 1) }.message)
                assertEquals(1, requests.size)
            }
        }
    }
}
