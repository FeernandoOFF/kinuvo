package kinuvo.server
import kinuvo.server.devices.PeerRegistry

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import kinuvo.protocol.push.WebPush
import kinuvo.server.plugin.Notification
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.push.PushMessage
import kinuvo.protocol.push.PushSubscription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

private val log = KotlinLogging.logger("kinuvo.push")

internal actual fun devicePush(peers: PeerRegistry, serverId: String): DevicePush? = if (peers.pushable) WebPushDevices(peers, serverId) else null

internal class WebPushDevices(private val peers: PeerRegistry, private val serverId: String, private val http: HttpClient = HttpClient(CIO) {
    followRedirects = false
    install(HttpTimeout) { requestTimeoutMillis = 15_000 }
}) : DevicePush {
    override suspend fun send(notification: Notification) = coroutineScope {
        val message = notification.message(serverId)
        val failures = peers.pushSubscriptions().filter { if (notification.urgent) it.urgent else it.activity }.map { subscription ->
            async {
                try { deliver(subscription, message) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { "${subscription.endpoint.substringBefore("/v1/")}: ${e.message}".also { log.warn { "Push to $it failed" } } }
            }
        }.awaitAll()
        Pushed(failures.count { it == null }, failures.filterNotNull())
    }

    /**
     * Null when the endpoint took [message], else why not; one that's gone is forgotten. Always high urgency: every push shows a
     * notification, and a normal one waits out Android Doze.
     */
    private suspend fun deliver(subscription: PushSubscription, message: ByteArray): String? {
        val body = WebPush.encrypt(message, WebPush.base64(subscription.p256dh), WebPush.base64(subscription.auth))
        val response = http.post(subscription.endpoint) {
            header("Content-Encoding", "aes128gcm")
            header("Content-Type", "application/octet-stream")
            header("TTL", "86400")
            header("Urgency", "high")
            setBody(body)
        }
        if (response.status == HttpStatusCode.NotFound || response.status == HttpStatusCode.Gone) {
            peers.dropPush(subscription.endpoint)
            return "${subscription.endpoint.substringBefore("/v1/")} no longer takes pushes; open the app on that Device to subscribe again"
        }
        check(response.status.value in 200..299) { "HTTP ${response.status.value}" }
        return null
    }

    override fun close() = http.close()
}

/** Keeps the encrypted record within APNs' and FCM's 4 KiB payloads once base64-encoded. */
internal fun Notification.message(serverId: String? = null): ByteArray {
    var body = body
    while (true) {
        val bytes = ProtocolJson.encodeToString(PushMessage.serializer(), PushMessage(title.take(200), body, agentId, sessionId, urgent, serverId, kind, approvalId)).encodeToByteArray()
        if (bytes.size <= MAX_PUSH_BYTES || body.isEmpty()) return bytes
        body = if (body.length < 8) "" else body.take(body.length * 3 / 4).trimEnd() + "…"
    }
}

internal const val MAX_PUSH_BYTES = 2700
