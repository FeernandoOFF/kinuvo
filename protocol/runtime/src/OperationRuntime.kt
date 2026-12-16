package kinuvo.protocol.runtime

import kinuvo.protocol.WireError
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.OperationDescriptor
import kotlinx.coroutines.flow.Flow
import kinuvo.protocol.WireErrorCode
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement

/** Authentication provenance survives resolution, including browser-specific restrictions. */
enum class CredentialMode { Bearer, Cookie }

/** A caller's credential as the gateway received it. Only the Server reads it. */
data class Credential(val value: String, val mode: CredentialMode = CredentialMode.Bearer) {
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
    /** Host-owned HTTP admission budgets. */
    val limits: GatewayLimits get() = GatewayLimits()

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
     * and Surface catalogs binds to it. [request] is the caller's own id for the call, which `voice.cancel` names.
     */
    suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String? = null): Outcome<JsonElement> =
        invoke(operation, params, credential)

    /**
     * Opens the view [operation] for [credential]: a [ViewUpdate.Snapshot] first, then deltas from the same cutoff. The flow
     * never completes on its own; it fails if the view can no longer be served.
     */
    suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>>

    /** Rechecks a view's resource access before resume and buffered delivery, without collecting its flow. */
    suspend fun authorizeView(operation: String, params: JsonElement, credential: Credential): Outcome<Unit> = when (val result = open(operation, params, credential)) {
        is Outcome.Ok -> Outcome.Ok(Unit)
        is Outcome.Failed -> result
    }

    /**
     * What the stream [stream] receives: the Server's events among [names] that [credential] may receive, updates of the Sessions it
     * subscribes to, and Device calls once it is its Device's elected stream. Names the Server lacks are ignored. The flow fails when
     * its holder fell behind, so a stream that misses events starts over instead of skipping them; it never completes on its own.
     */
    suspend fun events(names: Set<String>, credential: Credential, stream: String): Outcome<Flow<ServerEvent>> = Outcome.Ok(flow { awaitCancellation() })

    /** Answers the pending Device call [call] for the stream [stream]; `not_found` when it's no longer pending, `conflict` when [answer] names another generation. */
    suspend fun answer(call: String, answer: DeviceCallAnswer, credential: Credential, stream: String?): Outcome<Unit> =
        Outcome.Failed(WireError(WireErrorCode.NotFound, "No pending Device call $call"))

    /**
     * Marks the SDK instance holding [stream] connected, presence's first signal, until the returned [Attachment] detaches. A stream
     * holds one while a connection is attached.
     */
    suspend fun attach(credential: Credential, stream: String): Attachment = Attachment {}

    /** Returns once [credential] is revoked, expires, is rotated or loses a capability; immediately when it is already invalid. */
    suspend fun awaitInvalid(credential: Credential)
}
