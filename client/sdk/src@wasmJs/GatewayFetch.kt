package kinuvo.client

import io.ktor.client.fetchOptions
import io.ktor.client.request.HttpRequestBuilder
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.toJsString

// Ktor 3.6's JS/Wasm engine streams fetch's ReadableStream, including SSE, with request headers.
@OptIn(ExperimentalWasmJsInterop::class)
internal actual fun HttpRequestBuilder.sameOriginFetch() {
    fetchOptions { credentials = "same-origin".toJsString() }
}
