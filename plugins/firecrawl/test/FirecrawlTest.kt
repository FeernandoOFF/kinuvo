package kinuvo.plugins.firecrawl

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.PluginGrants
import kinuvo.server.plugin.PluginHosts
import kinuvo.server.plugin.instance
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kinuvo.server.plugin.SearchRegion
import kinuvo.server.plugin.WebResult
import kotlinx.serialization.json.*
import kotlin.test.*
import kinuvo.protocol.capability.*
private class FirecrawlTestFixture {
    val hosts = mutableListOf<PluginHosts>()
    val requests = mutableListOf<Pair<String, JsonObject>>()
    var reply = ""
    var status = HttpStatusCode.OK
    val http = HttpClient(MockEngine { req ->
        assertEquals("Bearer secret", req.headers[HttpHeaders.Authorization])
        requests += req.url.toString() to Json.parseToJsonElement((req.body as TextContent).text).jsonObject
        respond(reply, status, headersOf(HttpHeaders.ContentType, "application/json"))
    })
    val key = "\${pass://Kinuvo/Firecrawl/key}"
    val firecrawl = firecrawl(mapOf("apiKey" to key)) { if (it == key) "secret" else it }

     fun close() { hosts.forEach { it.close() }; http.close() }

    fun firecrawl(options: Map<String, String>, expand: suspend (String) -> String = { it }): kinuvo.server.plugin.WebSearch {
        val plugin = FirecrawlPlugin()
        val provider = plugin.webSearch.single()
        provider.checkOptions(options)
        val effective = provider.effectiveOptions(options)
        val runtime = PluginHosts(http) { _, value -> expand(value) }.also { hosts += it }
        val grants = PluginGrants(plugin.instance,
            network = effective.filterKeys { it in provider.hostAccess.network },
            secrets = effective.filterKeys { it in provider.hostAccess.secrets })
        return provider.configured(effective, runtime.bind(plugin.manifest, plugin.instance) { grants })
    }
}

val FirecrawlTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { FirecrawlTestFixture() } closeWith { close() } asContextForEach {
        test("sends derived region and settings override it", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    reply = """{"success":true,"data":{"web":[]}}"""
                    val region = SearchRegion("IE", "Dublin,Ireland")
                    firecrawl.search("doctor", 3, false, region)
                    assertEquals("IE", requests.last().second["country"]?.jsonPrimitive?.content)
                    assertEquals("Dublin,Ireland", requests.last().second["location"]?.jsonPrimitive?.content)
                    val configured = firecrawl(mapOf("apiKey" to "secret", "country" to "MX", "location" to "Mexico City,Mexico"))
                    configured.search("doctor", 3, false, region)
                    assertEquals("MX", requests.last().second["country"]?.jsonPrimitive?.content)
                    assertEquals("Mexico City,Mexico", requests.last().second["location"]?.jsonPrimitive?.content)
                }
            }
        }

        test("searches the web and news", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    reply = """{"success":true,"data":{"web":[{"title":"Kotlin","url":"https://kotlinlang.org","description":"A language"}]}}"""
                    assertEquals(listOf(WebResult("Kotlin", "https://kotlinlang.org", "A language")), firecrawl.search("kotlin", 3, false))
                    assertEquals("https://api.firecrawl.dev/v2/search", requests.last().first)
                    assertEquals("""{"query":"kotlin","limit":3,"sources":["web"]}""", requests.last().second.toString())

                    reply = """{"success":true,"data":{"news":[{"title":"KotlinConf","url":"https://n.example","snippet":"Talks","date":"2 days ago"}]}}"""
                    assertEquals("KotlinConf" to "2 days ago", firecrawl.search("kotlinconf", 5, news = true).single().let { it.title to it.date })
                }
            }
        }

        test("reads pages as markdown from a self hosted server", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val selfHosted = firecrawl(mapOf("apiKey" to "secret", "url" to "\${FIRECRAWL_URL}")) { if (it == "\${FIRECRAWL_URL}") "http://localhost:3002/" else it }
                    reply = """{"success":true,"data":{"markdown":"Hello","metadata":{"title":"Home","statusCode":200}}}"""
                    assertEquals("HTTP 200\n\n# Home\n\nHello", selfHosted.read("https://example.org"))
                    assertEquals("http://localhost:3002/v2/scrape", requests.last().first)
                }
            }
        }

        test("reports errors and missing keys", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    status = HttpStatusCode.PaymentRequired
                    reply = """{"success":false,"error":"Insufficient credits"}"""
                    assertEquals("Firecrawl search failed (HTTP 402): Insufficient credits", assertFailsWith<IllegalStateException> { firecrawl.search("x", 1, false) }.message)
                    assertFailsWith<IllegalArgumentException> { firecrawl(mapOf("apiKey" to " ")) }
                }
            }
        }

        test("validates interpolated urls before sending credentials", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    reply = """{"success":true,"data":{"web":[]}}"""
                    val options = mapOf("apiKey" to "secret", "url" to "\${FIRECRAWL_URL}/proxy")
                    firecrawl(options) { it.replace("\${FIRECRAWL_URL}", "https://search.example.org") }.search("test", 1, false)
                    assertEquals("https://search.example.org/proxy/v2/search", requests.single().first)
                    assertFailsWith<IllegalArgumentException> {
                        firecrawl(options) { it.replace("\${FIRECRAWL_URL}", "file:///tmp") }.search("test", 1, false)
                    }
                    assertEquals(1, requests.size)
                }
            }
        }
    }
}
