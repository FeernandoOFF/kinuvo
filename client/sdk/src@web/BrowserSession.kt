package kinuvo.client

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.request.HttpRequestBuilder
import kinuvo.protocol.runtime.BrowserAuth
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.Url
import kinuvo.protocol.connection.ConnectParams
import kinuvo.protocol.connection.ProtocolRange
import kinuvo.protocol.ProtocolJson
import kotlinx.browser.window

internal actual suspend fun HttpClient.prepareConnect(url: String, params: ConnectParams, rotate: Boolean): ConnectParams {
    val base = url.substringBefore("://").let { if (it == "wss") "https" else "http" } + "://" + url.substringAfter("://").substringBefore('/')
    requireSameOrigin(base)
    val request = params.copy(token = params.token?.takeUnless { it == "browser-session" })
    val response = post("$base/auth/${if (rotate) "rotate" else "session"}") {
        gatewayAuth(base, "")
        header(HttpHeaders.ContentType, "application/json")
        setBody(ProtocolJson.encodeToString(ConnectParams.serializer(), request))
    }
    if (response.status.value == 409) throw ProtocolMismatchException(runCatching { ProtocolJson.decodeFromString(ProtocolRange.serializer(), response.bodyAsText()) }.getOrNull())
    if (response.status.value == 401) throw AuthException("Invalid or expired browser session; pair this Device again")
    check(response.status.value == 204) { "Browser authentication failed (${response.status.value})" }
    return params.copy(token = null, pairingCode = null)
}

internal actual fun httpClient(block: HttpClientConfig<*>.() -> Unit) = HttpClient(block)

internal actual val usesBrowserSession = true

internal actual fun HttpRequestBuilder.gatewayAuth(baseUrl: String, token: String, browserSession: Boolean) {
    require(browserSession) { "Web clients require a browser session" }
    requireSameOrigin(baseUrl)
    header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
    sameOriginFetch()
}

private fun requireSameOrigin(base: String) {
    fun origin(value: String) = Url(value).let { Triple(it.protocol.name, it.host.lowercase(), it.port) }
    require(origin(base) == origin(window.location.href)) { "Open the web app at the Server's own HTTPS address" }
}

internal expect fun HttpRequestBuilder.sameOriginFetch()
