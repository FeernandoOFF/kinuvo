package kinuvo.protocol

import kinuvo.protocol.session.SessionEntryModule
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.contentOrNull

/** WebSocket text frames: requests, responses and server-pushed events (OpenClaw-style). */
@Serializable
sealed interface Frame {
    @Serializable @SerialName("req")
    data class Request(val id: String, val method: String, val params: JsonElement = JsonNull) : Frame

    @Serializable @SerialName("res")
    data class Response(val id: String, val ok: Boolean, val payload: JsonElement = JsonNull, @Serializable(with = WireErrorSerializer::class) val error: WireError? = null) : Frame

    @Serializable @SerialName("event")
    data class Event(val event: String, val payload: JsonElement, val seq: Long) : Frame
}

val ProtocolJson = Json {
    ignoreUnknownKeys = true
    /** A newer peer's enum value reads as the field's default instead of failing the whole message. */
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
    classDiscriminator = "type"
    serializersModule = SessionEntryModule
}

/** A request a peer answers with one result: a catalog [kinuvo.protocol.operation.Unary]. */
interface RequestType<P, R> {
    val name: String
    val params: KSerializer<P>
    val result: KSerializer<R>
}

/**
 * The wire protocol a Server and Device speak. Each side speaks [Minimum] through [Current]; a connection uses the newest
 * version both speak. Additive changes go through [ServerCapabilities] instead of a new version.
 */
object ProtocolVersion {
    const val Current = 9
    const val Minimum = 9
    const val Mismatch = "protocol_mismatch: Update the Server and Device to matching versions"

    /** The version to speak with a peer that speaks [minimum] through [version], or null when the ranges don't overlap. */
    fun negotiate(version: Int, minimum: Int = version): Int? = minOf(Current, version).takeIf { it >= maxOf(Minimum, minimum) }
}

/** A set of enum values that drops the ones this build doesn't know, so a newer peer's additions don't fail the message. */
open class KnownEnumSet<E : Enum<E>>(element: KSerializer<E>) : JsonTransformingSerializer<Set<E>>(SetSerializer(element)) {
    /** Named so payload descriptors can tell its elements tolerate unknown values. */
    @OptIn(ExperimentalSerializationApi::class)
    override val descriptor: SerialDescriptor = SerialDescriptor(SERIAL_NAME, SetSerializer(element).descriptor)
    private val names = (0 until element.descriptor.elementsCount).map(element.descriptor::getElementName).toSet()
    override fun transformDeserialize(element: JsonElement) =
        if (element is JsonArray) JsonArray(element.filter { (it as? JsonPrimitive)?.contentOrNull in names }) else element

    companion object {
        const val SERIAL_NAME = "kinuvo.protocol.KnownEnumSet"
    }
}

/** Requests a Device may have unanswered on one connection; the Server drops a connection that sends more. */
const val MAX_CONCURRENT_REQUESTS = 8
