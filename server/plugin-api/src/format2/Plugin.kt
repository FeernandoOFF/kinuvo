package kinuvo.server.plugin.format2

import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginDefinition
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.settings.SettingsSchema
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A format-2 plugin (ADR 0054). It declares its contributions in [manifest], answers the host's messages in [handle],
 * and reaches the kernel only through [call]'s ports. In-process Kotlin plugins pass envelopes unencoded.
 */
interface Plugin {
    val manifest: Manifest

    /** Answers [message] with a result or failure of the same id; [call] reaches the ports this invocation may use. */
    suspend fun handle(message: Envelope, call: Call): Envelope
}

/** The ABI's import: sends one message to the host's ports and returns its answer. */
fun interface Call {
    suspend operator fun invoke(message: Envelope): Envelope
}

/**
 * What a plugin contributes and needs. [access] names the [settings] fields an installation binds as network hosts
 * and secrets; declaring them confers nothing until the host grants them.
 */
@Serializable
data class Manifest(
    val plugin: PluginDefinition,
    val contributions: List<Contribution> = emptyList(),
    val settings: SettingsSchema = SettingsSchema(),
    val access: PluginAccess = PluginAccess(),
) {
    fun check() {
        require(contributions.map { it.target }.distinct().size == contributions.size) { "Duplicate contributions in ${plugin.id}" }
        require(settings.supported && settings.fields.map { it.key }.distinct().size == settings.fields.size) { "Invalid settings schema in ${plugin.id}" }
        require((access.network + access.secrets).all { it.isNotBlank() }) { "Access needs a resource name" }
        require(access.files.isEmpty()) { "Format 2 has no confined files port yet" }
    }
}

@Serializable
sealed interface Contribution {
    /** Where the host sends this contribution's messages. */
    val target: String

    /** A Server-wide service set up in Settings, e.g. web search or notifications. */
    @Serializable @SerialName("service")
    data class Service(val kind: ServiceKind, val id: String, val name: String = id) : Contribution {
        init { require(id.isNotBlank() && '/' !in id) { "A service needs an ID without '/', which separates installation instances" } }
        override val target get() = Envelope.service(id)
    }
}

/** Answers this message with [block]'s result, or with a failure carrying the exception's message. */
suspend fun Envelope.answer(block: suspend (Message) -> Message): Envelope = try {
    result(block(payload))
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    failure(Failed(e.message ?: e::class.simpleName ?: "Failed"))
}
