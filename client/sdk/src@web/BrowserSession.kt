package kinuvo.client

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.request.HttpRequestBuilder
import kinuvo.protocol.runtime.BrowserAuth
import io.ktor.client.request.header
import io.ktor.http.Url
import kotlinx.browser.window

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
