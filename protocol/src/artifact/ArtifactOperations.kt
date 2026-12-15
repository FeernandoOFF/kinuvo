package kinuvo.protocol.artifact

import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.Capability.Device
import kinuvo.protocol.operation.Capability.Management
import kinuvo.protocol.operation.ErrorType
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.OperationFamily
import kinuvo.protocol.operation.Retry
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer

/** Params that break a limit, such as an oversized page or an invalid design, are `invalid_params` with a message for the user. */
sealed class ArtifactError(override val code: String, override val message: String) : OperationError {
    data class NotFound(val id: String) : ArtifactError(WireErrorCode.NotFound, "No artifact '$id'")
    data class FileNotFound(val id: String, val path: String) : ArtifactError(WireErrorCode.NotFound, "No file '$path' in '$id'")
    /** The connection hasn't watched the Artifact's state. */
    data class NotWatching(val id: String) : ArtifactError(WireErrorCode.Conflict, "Watch the artifact's state before setting it")
    data class Invalid(val reason: String) : ArtifactError(WireErrorCode.InvalidParams, reason)

    companion object : ErrorType<ArtifactError>(ArtifactError::class, "artifacts", WireErrorCode.NotFound, WireErrorCode.Conflict, WireErrorCode.InvalidParams)
}

object ArtifactOperations : OperationFamily<ArtifactError>(ArtifactError, since = 9) {
    /** Every Artifact, newest first. */
    val List = query("artifacts.list", Unit.serializer(), ListSerializer(ArtifactInfo.serializer()), Device)
    val Get = query("artifact.get", ArtifactRef.serializer(), ArtifactData.serializer(), Device)
    /** The files of an Artifact kept as a folder; one `index.html` for any other. */
    val Files = query("artifact.files", ArtifactRef.serializer(), ArtifactFiles.serializer(), Device)
    /** Up to a chunk of one file of an Artifact; ask again from the next offset for the rest. */
    val ReadFile = query("artifact.file", ArtifactFileRef.serializer(), ArtifactFileChunk.serializer(), Device)
    /**
     * Replaces the content. Never resent: a late resend would write stale content over a newer save, and for a folder the
     * current manifest decides which file it replaces.
     */
    val Save = command("artifact.save", ArtifactSave.serializer(), ArtifactInfo.serializer(), Retry.Never, Management)
    /** Never resent: ids can be reused by a new Artifact with the same title, so a late resend can delete its replacement. */
    val Delete = command("artifact.delete", ArtifactRef.serializer(), Unit.serializer(), Retry.Never, Management)
    /**
     * Starts sending this connection the state of an Artifact page, and returns the latest. Never resent: a late resend
     * would undo a newer unwatch, and after a reconnect it would reach another connection.
     */
    val WatchState = command("artifact.state.watch", ArtifactRef.serializer(), ArtifactState.serializer(), Retry.Never, Device)
    /** Never resent, for the same reasons as [WatchState]. */
    val UnwatchState = command("artifact.state.unwatch", ArtifactRef.serializer(), Unit.serializer(), Retry.Never, Device)
    /**
     * Sets the state of a watched Artifact page; every other watching connection gets the state event. Never resent: a late
     * resend would put back an earlier state over a newer one, and a resend after an unwatch answers conflict.
     */
    val SetState = command("artifact.state.set", ArtifactStateSet.serializer(), Unit.serializer(), Retry.Never, Device)
    /** An Artifact was saved or deleted. */
    val ArtifactChanged = event("artifact.changed", ArtifactChange.serializer(), Device)
    /** Another connection set the state of an Artifact page this one watches. */
    val ArtifactStateChanged = event("artifact.state", ArtifactState.serializer(), Device)
}
