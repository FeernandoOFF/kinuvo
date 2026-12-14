package kinuvo.client

import io.ktor.client.request.HttpRequestBuilder

internal expect fun HttpRequestBuilder.gatewayAuth(baseUrl: String, token: String)
