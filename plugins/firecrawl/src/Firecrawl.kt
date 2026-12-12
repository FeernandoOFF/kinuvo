package kinuvo.plugins.firecrawl

import kinuvo.server.plugin.SearchRegion
import kinuvo.server.plugin.WebResult
import kinuvo.server.plugin.format2.*
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.plugin.*
import kinuvo.protocol.settings.*
import kotlinx.serialization.json.*

class FirecrawlPlugin : Plugin {
    override val manifest = Manifest(
        PluginDefinition("kinuvo.firecrawl", "Firecrawl"),
        listOf(Contribution.Service(ServiceKind.Search, "firecrawl", "Firecrawl")),
        SettingsSchema(listOf(
            SettingsField("country", "Country", description = "ISO country code; overrides the Server time zone."),
            SettingsField("location", "Location", description = "City and country; overrides the Server time zone."),
            SettingsField("apiKey", "API key", description = "From firecrawl.dev → API keys.", placeholder = "fc-…", required = true, sensitive = true),
            SettingsField("url", "Server URL", SettingsFieldType.Url, "Only for a self-hosted Firecrawl.", defaultValue = Firecrawl.DEFAULT_URL),
        )),
        PluginAccess(network = setOf("url"), secrets = setOf("apiKey")),
    )

    override suspend fun handle(message: Envelope, call: Call) = message.answer { payload ->
        when (payload) {
            is Lifecycle -> Done
            is Search -> SearchResults(firecrawl(call, payload.settings).search(payload.query, payload.limit, payload.news, payload.region))
            is ReadPage -> Page(firecrawl(call, payload.settings).read(payload.url))
            else -> error("Firecrawl can't handle ${payload::class.simpleName}")
        }
    }

    private fun firecrawl(call: Call, settings: Map<String, String>) = Firecrawl(Ports(call), settings["country"], settings["location"])
}

/** Search and page extraction through host-bound HTTP and credentials. */
class Firecrawl(private val ports: Ports, private val country: String? = null, private val location: String? = null) {
    suspend fun search(query: String, limit: Int, news: Boolean, region: SearchRegion? = null): List<WebResult> {
        val source = if (news) "news" else "web"
        val data = call("search", buildJsonObject {
            put("query", query)
            (country?.takeIf { it.isNotBlank() } ?: region?.country)?.let { put("country", it) }
            (location?.takeIf { it.isNotBlank() } ?: region?.location)?.let { put("location", it) }
            put("limit", limit)
            putJsonArray("sources") { add(source) }
        })
        return (data?.get(source) as? JsonArray).orEmpty().map { it.jsonObject }.map {
            WebResult(it.text("title"), it.text("url"), it.text("description").ifEmpty { it.text("snippet") }, it.text("date").ifEmpty { null })
        }
    }

    suspend fun read(url: String): String? {
        val data = call("scrape", buildJsonObject {
            put("url", url)
            putJsonArray("formats") { add("markdown") }
            put("onlyMainContent", true)
        }) ?: return null
        val markdown = data.text("markdown").ifBlank { return null }
        val meta = data["metadata"] as? JsonObject
        val title = meta?.text("title")?.ifBlank { null }
        val status = meta?.get("statusCode")?.jsonPrimitive?.intOrNull
        return listOfNotNull(status?.let { "HTTP $it" }, title?.let { "# $it" }, markdown).joinToString("\n\n")
    }

    private suspend fun call(endpoint: String, body: JsonObject): JsonObject? {
        val key = checkNotNull(ports.secret(KEY)) { "Set an API key" }
        val res = ports.http(PluginHttpRequest(URL, listOf("v2", endpoint), "POST",
            headers = mapOf("Authorization" to "Bearer $key", "Content-Type" to "application/json"), body = body.toString()))
        val text = res.body
        val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (res.status !in 200..299 || json?.get("success")?.jsonPrimitive?.booleanOrNull == false) {
            error("Firecrawl $endpoint failed (HTTP ${res.status}): ${json?.text("error")?.ifBlank { null } ?: text.take(300)}")
        }
        return json?.get("data") as? JsonObject
    }

    private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()

    companion object {
        const val DEFAULT_URL = "https://api.firecrawl.dev"
        const val KEY = "apiKey"
        const val URL = "url"
    }
}
