package kinuvo.gateways.http

import kinuvo.protocol.runtime.Attachment
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.GatewayLimits
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Reservations are released in route finally blocks, including cancelled requests. */
internal class Admission(private val limits: GatewayLimits) {
    private val lock = Mutex()
    private val posts = HashMap<String?, Int>()
    private var active = 0
    private val streams = HashMap<String, Int>()

    suspend fun post(credential: Credential?, reserved: Boolean): Attachment? = lock.withLock {
        val count = posts[credential?.value] ?: 0
        if (count >= limits.concurrentPosts + if (reserved) limits.reservedPosts else 0) return null
        posts[credential?.value] = count + 1
        Attachment { lock.withLock { if (posts[credential?.value] == 1) posts.remove(credential?.value) else posts[credential?.value] = posts.getValue(credential?.value) - 1 } }
    }

    suspend fun stream(credential: Credential): Attachment? = lock.withLock {
        val count = streams[credential.value] ?: 0
        if (active >= limits.activeStreams || count >= limits.activeStreamsPerCredential) return null
        active++
        streams[credential.value] = count + 1
        Attachment { lock.withLock {
            active--
            if (streams[credential.value] == 1) streams.remove(credential.value) else streams[credential.value] = streams.getValue(credential.value) - 1
        } }
    }
}
