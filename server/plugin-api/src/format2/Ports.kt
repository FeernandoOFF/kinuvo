package kinuvo.server.plugin.format2

import kinuvo.protocol.plugin.PluginHttpRequest
import kinuvo.protocol.plugin.PluginHttpResponse
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch

/** A plugin's typed view of [call]: the ports it may reach in one invocation. */
@OptIn(ExperimentalAtomicApi::class)
class Ports(private val call: Call) {
    private val ids = AtomicLong(0)

    suspend fun http(request: PluginHttpRequest): PluginHttpResponse = (send(Envelope.HTTP, HttpCall(request)) as HttpResult).response

    /** The value the installation binds to [name], or null when it binds none. */
    suspend fun secret(name: String): String? = (send(Envelope.SECRETS, SecretCall(name)) as SecretValue).value

    private suspend fun send(target: String, payload: Message): Message {
        val id = ids.incrementAndFetch()
        val answer = call(Envelope(id, Envelope.Kind.Call, target, payload))
        check(answer.id == id && answer.target == target) { "Answer to another message" }
        return when (answer.kind) {
            Envelope.Kind.Result -> answer.payload
            Envelope.Kind.Failure -> when (val failure = answer.payload) {
                is Refused -> throw PortRefused(failure.resource)
                is Failure -> throw PortFailed(failure.message)
                else -> error("Malformed failure")
            }
            Envelope.Kind.Call -> error("A port answered with a call")
        }
    }
}

class PortRefused(val resource: String) : IllegalStateException("No access to $resource")

class PortFailed(message: String) : IllegalStateException(message)
