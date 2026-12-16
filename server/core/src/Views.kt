package kinuvo.server

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireError
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.operation.OperationError
import kinuvo.protocol.operation.View
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ViewUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement

/**
 * Where a view's state comes from: [watch] calls back after any change that may touch it, [snapshot] reads the current state and [diff]
 * turns one snapshot into the next as a delta (null when nothing changed). Every delta is the difference between two snapshots read
 * after the change, so a change that the first snapshot already holds, or that several callbacks report, adds nothing.
 */
class ViewSource<S, D>(val watch: (onChange: () -> Unit) -> AutoCloseable, val snapshot: suspend () -> S, val diff: (S, S) -> D?)

/** Opens [view] with [params]: params that don't decode are `invalid_params`, and an [E] the handler raises is sent by its code. */
suspend fun <P, S, D, E : OperationError> openView(view: View<P, S, D, E>, params: JsonElement,
    block: suspend context(Raise<E>) (P) -> ViewSource<S, D>): Outcome<Flow<ViewUpdate>> {
    return openViewStream(view, params) { block(it).updates(view) }
}

suspend fun <P, S, D, E : OperationError> openViewStream(view: View<P, S, D, E>, params: JsonElement,
    block: suspend context(Raise<E>) (P) -> Flow<ViewUpdate>): Outcome<Flow<ViewUpdate>> {
    val decoded = try {
        ProtocolJson.decodeFromJsonElement(view.params, params)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return Outcome.Failed(WireError(WireErrorCode.InvalidParams, e.message ?: "Invalid params for ${view.name}"))
    }
    return when (val source = either { block(decoded) }) {
        is Either.Left -> Outcome.Failed(source.value.toWireError())
        is Either.Right -> Outcome.Ok(source.value)
    }
}

/** The view's revisions: a snapshot at 0, then a delta for each change, naming the revision it applies to. Changes that arrive while one is read coalesce. */
private fun <S, D> ViewSource<S, D>.updates(view: View<*, S, D, *>): Flow<ViewUpdate> = flow {
    val changed = Channel<Unit>(Channel.CONFLATED)
    val registration = watch { changed.trySend(Unit) }
    try {
        var revision = 0L
        var current = snapshot()
        emit(ViewUpdate.Snapshot(revision, ProtocolJson.encodeToJsonElement(view.snapshot, current)))
        while (true) {
            changed.receive()
            val next = snapshot()
            val delta = diff(current, next) ?: continue
            current = next
            emit(ViewUpdate.Delta(revision, ++revision, ProtocolJson.encodeToJsonElement(view.delta, delta)))
        }
    } finally {
        registration.close()
        changed.close()
    }
}
