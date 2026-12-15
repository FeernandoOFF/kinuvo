package kinuvo.client

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

interface TailcatForward {
    val port: Int
    suspend fun close()
    suspend fun invalidate() = close()
}

/** A paired tunnel: [link] is the secret to keep and [open]; [payload] is what the Server sent while pairing. */
class TailcatPairing(val link: String, val payload: String, val name: String) {
    override fun toString() = "TailcatPairing(name=$name)"
}

interface TailcatForwarder {
    val supported: Boolean
    /** Pairs this Device with the Server that showed [invite]. */
    suspend fun pair(invite: String, device: String): TailcatPairing
    suspend fun open(link: String): TailcatForward
}

object UnsupportedTailcatForwarder : TailcatForwarder {
    override val supported = false
    override suspend fun pair(invite: String, device: String): TailcatPairing = error("Tailcat connections are not supported on this platform yet")
    override suspend fun open(link: String): TailcatForward = error("Tailcat connections are not supported on this platform yet")
}

class SharedTailcatForwarder(private val native: TailcatForwarder) : TailcatForwarder {
    override val supported get() = native.supported
    private val lock = Mutex()
    private class Shared(val forward: TailcatForward, var users: Int = 0)
    private val forwards = mutableMapOf<String, Shared>()

    override suspend fun pair(invite: String, device: String) = native.pair(invite, device)

    override suspend fun open(link: String): TailcatForward = lock.withLock {
        val shared = forwards[link] ?: Shared(native.open(link)).also { forwards[link] = it }
        shared.users++
        object : TailcatForward {
            override val port get() = shared.forward.port
            private var released = false
            override suspend fun close() = withContext(NonCancellable) {
                lock.withLock {
                    if (!released) {
                        released = true
                        shared.users--
                        if (shared.users == 0 && forwards[link] === shared) {
                            forwards.remove(link)
                            shared.forward.close()
                        }
                    }
                }
            }
            override suspend fun invalidate() = withContext(NonCancellable) {
                lock.withLock {
                    if (forwards[link] === shared) {
                        forwards.remove(link)
                        shared.forward.close()
                    }
                }
            }
        }
    }
}

/** One instance holds its HTTP base across bootstrap, its stream and concurrent POSTs. */
internal class TailcatHttpBase(private val link: String, private val forwarder: SharedTailcatForwarder) {
    private val lock = Mutex()
    private var forward: TailcatForward? = null

    suspend fun url(): String = lock.withLock {
        check(forwarder.supported) { "Tailcat connections are not supported on this platform yet" }
        val current = forward ?: withContext(NonCancellable) { forwarder.open(link) }.also { forward = it }
        "http://127.0.0.1:${current.port}"
    }

    suspend fun currentUrl(): String? = lock.withLock { forward?.let { "http://127.0.0.1:${it.port}" } }

    suspend fun lease(url: String): TailcatForward? = lock.withLock {
        forward?.takeIf { url.startsWith("http://127.0.0.1:${it.port}/") }
    }

    suspend fun invalidate(expected: TailcatForward) = withContext(NonCancellable) {
        lock.withLock {
            if (forward === expected) {
                forward = null
                try { expected.invalidate() } finally { expected.close() }
            }
        }
    }

    suspend fun close() = withContext(NonCancellable) {
        lock.withLock { val current = forward; forward = null; current?.close() }
    }
}

fun tailcatHttpTransport(link: String, forwarder: TailcatForwarder, token: String): SdkTransport =
    httpTransport("http://127.0.0.1", token, tailcat = TailcatHttpBase(link, forwarder as? SharedTailcatForwarder ?: SharedTailcatForwarder(forwarder)))
