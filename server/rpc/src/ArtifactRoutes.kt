package kinuvo.server.rpc

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.protocol.Api
import kinuvo.protocol.artifact.ArtifactError
import kinuvo.protocol.artifact.ArtifactOperations
import kinuvo.protocol.artifact.ArtifactState

internal fun RouteBuilder.artifactRoutes() = with(ArtifactOperations) {
    bind(List) { server.artifacts.list() }
    bind(Get) { server.artifacts.get(it.id) }
    bind(Files) { server.artifacts.files(it.id) }
    bind(ReadFile) { server.artifacts.readFile(it.id, it.path, it.offset, it.length) }
    bind(Save) { invalidAsDeclared { server.artifacts.replace(it.id, it.content) } }
    bind(Delete) { server.artifacts.delete(it.id) }
    // Ordered, so a presenter's quick taps reach the other Devices in the order they were made.
    bind(WatchState, ordered = true) {
        server.artifacts.get(it.id)
        if (!caller.subscribes) raise(ArtifactError.NotWatching(it.id))
        ArtifactState(it.id, server.artifacts.states.watch(it.id, caller.subscriber) { change -> caller.offer(Api.ArtifactStateChanged, change) })
    }
    bind(UnwatchState, ordered = true) { server.artifacts.states.unwatch(it.id, caller.subscriber) }
    bind(SetState, ordered = true) {
        if (!server.artifacts.states.watching(it.id, caller.subscriber)) raise(ArtifactError.NotWatching(it.id))
        invalidAsDeclared { server.artifacts.states.set(it.id, caller.subscriber, it.state) }
    }
}

/** Artifacts and their states check size limits and designs with `require`, whose messages are written for the user. */
context(_: Raise<ArtifactError>)
private inline fun <T> invalidAsDeclared(block: () -> T): T =
    try { block() } catch (e: IllegalArgumentException) { raise(ArtifactError.Invalid(e.message ?: "Invalid artifact")) }
