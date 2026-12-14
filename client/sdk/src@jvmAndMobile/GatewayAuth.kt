package kinuvo.client

import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders

internal actual fun HttpRequestBuilder.gatewayAuth(baseUrl: String, token: String) {
    header(HttpHeaders.Authorization, "Bearer $token")
}
