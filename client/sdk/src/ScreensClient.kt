package kinuvo.client

import kinuvo.protocol.*
import kinuvo.protocol.browser.*
import kinuvo.protocol.screen.*
import kotlinx.coroutines.*

/** Calls are sent once. After an unknown mutation outcome, observe before acting again. */
class ScreensClient(private val client: KinuvoClient) {
    suspend fun open(request: ScreenOpen) = request(ScreenOperations.Open, request, 360_000)
    suspend fun list(owner: BrowserOwner? = null) = request(ScreenOperations.List, owner)
    suspend fun watch(screen: ScreenRef, thumbnail: Boolean = false) = request(ScreenOperations.Watch, ScreenWatch(screen, thumbnail))
    suspend fun unwatch(subscription: String) = request(ScreenOperations.Unwatch, subscription)
    suspend fun ack(frame: ScreenFrameAck) = request(ScreenOperations.Ack, frame)
    suspend fun control(request: ScreenControlRequest) = request(ScreenOperations.Control, request)
    suspend fun input(request: ScreenInputRequest) = request(ScreenOperations.Input, request)
    suspend fun command(request: ScreenCommand) = request(ScreenOperations.Command, request)
    private suspend fun <P, R> request(method: RequestType<P, R>, params: P, timeout: Long = 60_000): R = try {
        withTimeout(timeout) { client.call(method, params) }
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("Screen request timed out; observe before sending input again", e)
    }

    val changes get() = client.events(Api.ScreensChanged)
    val frames get() = client.events(Api.ScreenFrame)
    val status get() = client.events(Api.ScreenStatus)
}
