package kinuvo.protocol.runtime

import kinuvo.protocol.WireError
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** The SSE event names of an SDK instance's event stream (ADR 0053). */
object StreamEvents {
    const val MaxViews = 32
    const val MaxFrameBytes = 15 * 1024 * 1024

    /** Opens every connection: a [StreamOpened]. */
    const val Opened = "kinuvo:stream"
    /** A [ViewEvent] carrying a snapshot; it replaces the view, so after the first one it is a reset. */
    const val Snapshot = "kinuvo:snapshot"
    /** A [ViewEvent] carrying a delta on top of its `base` revision. */
    const val Delta = "kinuvo:delta"
    /** A [ViewFailed]: the view could not be opened. */
    const val ViewFailed = "kinuvo:viewFailed"
    /** A [WireError]: the stream closes after it, e.g. because its credential was revoked. */
    const val Closed = "kinuvo:closed"
    /**
     * A [ServerEvent]: one of a family the connection asked for, or an update of a Session this stream subscribed to. Events carry no
     * revision: a stream that didn't resume missed some, and its subscriptions ended with the old stream.
     */
    const val Event = "kinuvo:event"
    /** A [DeviceCall] for the Device whose elected stream this is; it answers with `POST /device-calls/{id}`. */
    const val DeviceCall = "kinuvo:deviceCall"

    /** The query parameter listing the views to attach, a JSON array of [ViewRequest]. */
    const val ViewsParameter = "views"
    /** The query parameter listing the event families to receive, a JSON array of event names. */
    const val EventsParameter = "events"
    /** The request header naming the caller's own stream, so per-instance state such as presence binds to that SDK instance. */
    const val StreamHeader = "Kinuvo-Stream"
    /** On a fresh GET, retires this caller's previous stream and its resources before opening the replacement. */
    const val ReplaceHeader = "Kinuvo-Replace-Stream"
    /** The request header carrying the caller's own id for a call, so `voice.cancel` can name a running voice request. */
    const val RequestHeader = "Kinuvo-Request"
}

/**
 * A call the Server makes to the Device that elected this stream: the device call [operation] with [params]. Its answer must name the
 * same [generation] and arrive before [deadline] (epoch milliseconds); only the first answer counts.
 */
@Serializable
data class DeviceCall(val id: String, val operation: String, val generation: Long, val deadline: Long, val params: JsonElement)

/** A Device's answer to a [DeviceCall]: its encoded [result], or the [error] it failed with. */
@Serializable
data class DeviceCallAnswer(val generation: Long, val result: JsonElement? = null, val error: WireError? = null)

/** One Server event, such as `devices.changed`, by its catalog [name]. */
@Serializable
data class ServerEvent(val name: String, val payload: JsonElement)

/** A view to attach to the stream: the client's [id] for it, the view [operation] and its [params]. */
@Serializable
data class ViewRequest(val id: String, val operation: String, val params: JsonElement = JsonObject(emptyMap()))

/**
 * Starts each connection. [resumed] is true when the connection replays the [stream] it named after a drop; otherwise every view
 * starts over with a snapshot. A change of [epoch] means the Server restarted.
 */
@Serializable
data class StreamOpened(val stream: String, val epoch: String, val resumed: Boolean)

/** A view's snapshot or delta: [base] is set only for a delta. */
@Serializable
data class ViewEvent(val view: String, val epoch: String, val revision: Long, val base: Long? = null, val payload: JsonElement)

@Serializable
data class ViewFailed(val view: String, val error: WireError)

/** An SSE event id: the stream and its transport sequence, which `Last-Event-ID` sends back on reconnect. */
data class StreamPosition(val stream: String, val sequence: Long) {
    override fun toString() = "$stream:$sequence"

    companion object {
        fun parse(value: String?): StreamPosition? {
            val stream = value?.substringBeforeLast(':', "")?.takeIf { it.isNotEmpty() } ?: return null
            val sequence = value.substringAfterLast(':').toLongOrNull()?.takeIf { it >= 0 } ?: return null
            return StreamPosition(stream, sequence)
        }
    }
}
