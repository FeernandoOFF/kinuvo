package kinuvo.client

import kinuvo.protocol.*
import kinuvo.protocol.browser.*
import kinuvo.protocol.screen.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Calls are sent once. After an unknown mutation outcome, observe before acting again. */
class ScreensClient(private val client: KinuvoClient) {
    suspend fun open(request: ScreenOpen) = request(ScreenOperations.Open, request, 360_000)
    suspend fun list(owner: BrowserOwner? = null) = request(ScreenOperations.List, owner)
    suspend fun watch(screen: ScreenRef, thumbnail: Boolean = false) = request(ScreenOperations.Watch, ScreenWatch(screen, thumbnail))
    suspend fun unwatch(subscription: String) {
        request(ScreenOperations.Unwatch, subscription)
        acknowledgements.withLock { acknowledged.remove(subscription) }
    }
    private val acknowledgements = Mutex()
    private var stream: String? = null
    private val acknowledged = mutableMapOf<String, ScreenFrameAck>()
    suspend fun ack(frame: ScreenFrameAck) {
        val opening = client.streamOpenings?.value ?: return request(ScreenOperations.Ack, frame)
        acknowledgements.withLock {
            if (client.streamOpenings?.value?.opened?.stream != opening.opened.stream) throw DisconnectedException()
            if (stream != opening.opened.stream) { stream = opening.opened.stream; acknowledged.clear() }
            val previous = acknowledged[frame.subscription]
            if (previous?.epoch == frame.epoch && previous.sequence >= frame.sequence) return@withLock
            request(ScreenOperations.Ack, frame)
            acknowledged[frame.subscription] = frame
        }
    }
    suspend fun control(request: ScreenControlRequest) = request(ScreenOperations.Control, request)
    suspend fun input(request: ScreenInputRequest) = request(ScreenOperations.Input, request)
    suspend fun command(request: ScreenCommand) = request(ScreenOperations.Command, request)
    private suspend fun <P, R> request(method: RequestType<P, R>, params: P, timeout: Long = 60_000): R = try {
        withTimeout(timeout) { client.call(method, params) }
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("Screen request timed out; observe before sending input again", e)
    }

    val changes get() = client.events(ScreenOperations.ScreensChanged)
    val frames get() = client.events(ScreenOperations.ScreenFrame)
    val status get() = client.events(ScreenOperations.ScreenStatus)
}
