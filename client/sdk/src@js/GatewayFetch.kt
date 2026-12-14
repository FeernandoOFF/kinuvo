package kinuvo.client

import io.ktor.client.fetchOptions
import io.ktor.client.request.HttpRequestBuilder

// Ktor 3.6's JS/Wasm engine streams fetch's ReadableStream, including SSE, with request headers.
internal actual fun HttpRequestBuilder.sameOriginFetch() {
    fetchOptions { credentials = "same-origin" }
}
