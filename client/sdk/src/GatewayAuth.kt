package kinuvo.client

import io.ktor.client.request.HttpRequestBuilder

internal expect val usesBrowserSession: Boolean

internal expect fun HttpRequestBuilder.gatewayAuth(baseUrl: String, token: String, browserSession: Boolean = usesBrowserSession)
