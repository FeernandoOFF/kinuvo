package kinuvo.client

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig

internal expect fun httpClient(block: HttpClientConfig<*>.() -> Unit): HttpClient
