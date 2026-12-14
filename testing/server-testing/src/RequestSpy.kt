package kinuvo.testing.server

import kotlinx.serialization.json.JsonElement
import kinuvo.protocol.RequestType
import kinuvo.protocol.ProtocolJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout

/** Records the requests clients send to a [TestServer], for call-count assertions. */
class RequestSpy {
    data class Request(val method: String, val params: JsonElement, val stream: String? = null)
    private val seen = MutableStateFlow(emptyList<Request>())

    val requests: List<Request> get() = seen.value
    val methods: List<String> get() = requests.map { it.method }

    internal fun record(operation: String, params: JsonElement, stream: String? = null) {
        seen.update { it + Request(operation, params, stream) }
    }

    fun count(method: String) = requests.count { it.method == method }

    fun count(method: RequestType<*, *>) = count(method.name)

    fun <P> params(method: RequestType<P, *>): List<P> =
        requests.filter { it.method == method.name }.map { ProtocolJson.decodeFromJsonElement(method.params, it.params) }

    /** Waits for at least [count] requests of [method], for requests still in flight when a test asserts. */
    suspend fun await(method: RequestType<*, *>, count: Int = 1, timeoutMillis: Long = 5_000) {
        withTimeout(timeoutMillis) { seen.first { requests -> requests.count { it.method == method.name } >= count } }
    }

    fun clear() = seen.update { emptyList() }
}
