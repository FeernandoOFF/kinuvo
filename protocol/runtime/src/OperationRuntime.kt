package kinuvo.protocol.runtime

import kinuvo.protocol.WireError
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.OperationDescriptor
import kotlin.jvm.JvmInline
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonElement

/** A caller's credential as the gateway received it, such as a bearer token. Only the Server reads it. */
@JvmInline
value class Credential(val value: String) {
    override fun toString() = "Credential(…)"
}

/** A held [OperationRuntime.attach]; [detach] releases it, once. */
fun interface Attachment {
    suspend fun detach()
}

/** What invoking an operation gave: its encoded result or a [WireError]. */
sealed interface Outcome<out T> {
    data class Ok<T>(val value: T) : Outcome<T>
    data class Failed(val error: WireError) : Outcome<Nothing>
}

/**
 * One change to an open view. A [Snapshot] replaces the view at [revision]; a [Delta] applies only on top of [base] and
 * moves the view to [revision]. A fresh [Snapshot] after the first one is a reset: the Server lost changes for this view.
 */
sealed interface ViewUpdate {
    val revision: Long

    data class Snapshot(override val revision: Long, val payload: JsonElement) : ViewUpdate
    data class Delta(val base: Long, override val revision: Long, val payload: JsonElement) : ViewUpdate
}

/**
 * The narrow contract between a gateway and a Server. Every call carries the caller's [Credential]; the Server authorises it
 * against the operation's declared capabilities, so a gateway holds no per-operation code and no access rules.
 */
interface OperationRuntime {
    /** Changes with every Server start; a stream that sees another epoch resets its views. */
    val epoch: String

    /** The operations this Server serves. */
    val catalog: List<OperationDescriptor>

    /** What [credential] grants, or null when it is missing, unknown, expired, revoked or rotated. */
    suspend fun capabilities(credential: Credential): Set<Capability>?

    /** Invokes the query or command [operation] with encoded [params]. */
    suspend fun invoke(operation: String, params: JsonElement, credential: Credential): Outcome<JsonElement>

    /**
     * Invokes [operation] for the SDK instance holding [stream], an attached stream's id or null; per-instance state such as presence
     * and Surface catalogs binds to it.
     */
    suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?): Outcome<JsonElement> = invoke(operation, params, credential)

    /**
     * Opens the view [operation] for [credential]: a [ViewUpdate.Snapshot] first, then deltas from the same cutoff. The flow
     * never completes on its own; it fails if the view can no longer be served.
     */
    suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>>

    /**
     * The Server's events among [names] that [credential] may receive, as they happen. Names this Server lacks are ignored. The flow
     * fails when its holder fell behind, so a stream that misses events starts over instead of skipping them.
     */
    suspend fun events(names: Set<String>, credential: Credential): Outcome<Flow<ServerEvent>> = Outcome.Ok(emptyFlow())

    /**
     * Marks the SDK instance holding [stream] connected, presence's first signal, until the returned [Attachment] detaches. A stream
     * holds one while a connection is attached.
     */
    suspend fun attach(credential: Credential, stream: String): Attachment = Attachment {}

    /** Returns once [credential] is revoked, expires, is rotated or loses a capability; immediately when it is already invalid. */
    suspend fun awaitInvalid(credential: Credential)
}
