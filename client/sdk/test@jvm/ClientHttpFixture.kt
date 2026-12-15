@file:kinuvo.testing.RealTime

package kinuvo.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.ConnectionDescription
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.JsonElement

internal class ClientHttpFixture(dispatcher: CoroutineDispatcher = Dispatchers.Default) {
    var bootstrap: suspend (HttpRequestData) -> Pair<HttpStatusCode, String> = {
        HttpStatusCode.OK to ProtocolJson.encodeToString(BootstrapResult.serializer(), BootstrapResult("token", ConnectionDescription(
            operations = emptyList(), events = emptyList(), granted = emptySet(), serverName = "Test",
            deviceId = "device", capabilities = ServerCapabilities("server"))))
    }
    var operation: suspend (String, JsonElement) -> String = { _, _ -> "{}" }
    var operationStatus: (String) -> HttpStatusCode = { HttpStatusCode.OK }
    val bodies = Channel<ByteChannel>(Channel.UNLIMITED)
    val requests = Channel<HttpRequestData>(Channel.UNLIMITED)
    private var next = 0
    val http = HttpClient(MockEngine) {
        engine {
            this.dispatcher = dispatcher
            addHandler { request ->
                requests.send(request)
                when (request.url.encodedPath) {
                    "/auth/device" -> bootstrap(request).let { (status, body) -> respond(body, status) }
                    "/events" -> {
                        val body = ByteChannel(autoFlush = true)
                        body.writeStringUtf8("event: kinuvo:stream\ndata: {\"stream\":\"s${++next}\",\"epoch\":\"e\",\"resumed\":false}\n\n")
                        bodies.send(body)
                        respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                    }
                    else -> respond(operation(request.url.encodedPath.substringAfterLast('/'),
                        ProtocolJson.parseToJsonElement(request.body.toByteArray().decodeToString())), operationStatus(request.url.encodedPath.substringAfterLast('/')))
                }
            }
        }
    }
    fun transport() = HttpTransport("https://test", "saved", http).also { it.ownedHttp = http }
    fun client(transport: SdkTransport = transport(), registerDeviceTools: Boolean = true) = KinuvoClient("https://test", "Device", token = "saved", transport = transport, registerDeviceTools = registerDeviceTools)
    fun close() = http.close()
}
