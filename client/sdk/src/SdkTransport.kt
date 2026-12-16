package kinuvo.client

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.WireError
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BootstrapResult
import kinuvo.protocol.connection.ConnectionDescription
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.DeviceCall
import kinuvo.protocol.runtime.DeviceCallAnswer
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewRequest
import kotlinx.coroutines.flow.StateFlow
import kotlin.uuid.Uuid

/** One SDK instance's operations, event stream and lifecycle, over HTTP or a direct runtime port. */
interface SdkTransport {
    val stream: StateFlow<StreamOpened?>
    val opening: StateFlow<StreamOpening?>
    val connectedStream: StateFlow<String?>
    val catalog: StateFlow<ConnectionDescription?>
    suspend fun bootstrap(params: BootstrapParams): BootstrapResult
    suspend fun discover(): ConnectionDescription
    suspend fun rotateToken(): String
    suspend fun replaceCredential(token: String)
    suspend fun <P, R> call(method: RequestType<P, R>, params: P, requestId: String = Uuid.random().toString(), idempotencyKey: String? = null): R
    suspend fun answer(call: DeviceCall, answer: DeviceCallAnswer, received: StreamOpening)
    fun remaining(call: DeviceCall): Long
    suspend fun eventFamilies(names: Set<String>)
    suspend fun <P, S, D> watch(view: View<P, S, D, *>, params: P, apply: (S, D) -> S): WatchedView<S> = watch(view, params, apply, null)
    suspend fun <P, S, D> watch(view: View<P, S, D, *>, params: P, apply: (S, D) -> S, observe: ((ViewChange<S, D>) -> Unit)?): WatchedView<S>
    suspend fun unwatch(id: String)
    fun reconnectNow()
    fun setActive(active: Boolean)
    fun acquireConnectionLease(): ConnectionLease
    suspend fun run(onEvent: suspend (ServerEvent) -> Unit = {}, onOpened: suspend (StreamOpening) -> Unit = {},
                    onDeviceCall: suspend (DeviceCall) -> Unit = {}, onEnded: suspend (StreamEnd) -> Unit = {},
                    retry: Boolean = true, initialize: suspend () -> Unit = {})
    suspend fun connect(onEvent: suspend (ServerEvent) -> Unit = {}, onOpened: suspend (StreamOpening) -> Unit = {},
                        onDeviceCall: suspend (DeviceCall) -> Unit = {}): StreamEnd
    fun close()
    suspend fun dispose()
}

sealed interface ViewChange<out S, out D> {
    data class Snapshot<S>(val value: S) : ViewChange<S, Nothing>
    data class Delta<D>(val value: D) : ViewChange<Nothing, D>
}

internal class TransportWatch<P, S, D>(val request: ViewRequest, private val view: View<P, S, D, *>, private val apply: (S, D) -> S, private val observe: ((ViewChange<S, D>) -> Unit)?, release: suspend () -> Unit) {
    val watched = WatchedView<S>(request.id, release)
    private var epoch: String? = null
    private var revision = -1L
    fun receive(event: ViewEvent): Boolean {
        if (event.base == null) {
            val snapshot = ProtocolJson.decodeFromJsonElement(view.snapshot, event.payload)
            if (epoch != null) watched.resetCount.value++
            epoch = event.epoch
            revision = event.revision
            observe?.invoke(ViewChange.Snapshot(snapshot))
            watched.current.value = snapshot
            watched.failure.value = null
            return true
        }
        val current = watched.current.value
        if (event.epoch != epoch || event.base != revision || current == null) return false
        val delta = ProtocolJson.decodeFromJsonElement(view.delta, event.payload)
        val next = apply(current, delta)
        observe?.invoke(ViewChange.Delta(delta))
        revision = event.revision
        watched.current.value = next
        return true
    }
    fun fail(error: WireError) { watched.failure.value = error }
}
