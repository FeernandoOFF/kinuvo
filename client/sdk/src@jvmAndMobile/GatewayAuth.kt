package kinuvo.client

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import kinuvo.protocol.runtime.BrowserAuth

internal actual val usesBrowserSession = false

internal actual fun HttpRequestBuilder.gatewayAuth(baseUrl: String, token: String, browserSession: Boolean) {
    if (browserSession) header(BrowserAuth.ClientHeader, BrowserAuth.ClientVersion)
    else header(HttpHeaders.Authorization, "Bearer $token")
}
