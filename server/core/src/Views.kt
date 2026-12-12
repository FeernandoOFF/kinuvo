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
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement

/**
 * Where a view's state comes from. [subscribe] registers before [snapshot] is read, so no change between them is lost; a change
 * the snapshot already holds arrives again as a delta, so deltas must be idempotent. [subscribe] returns its registration.
 */
class ViewSource<S, D>(val subscribe: (onChange: (D) -> Unit) -> AutoCloseable, val snapshot: suspend () -> S)

/** Opens [view] with [params]: params that don't decode are `invalid_params`, and an [E] the handler raises is sent by its code. */
suspend fun <P, S, D, E : OperationError> openView(view: View<P, S, D, E>, params: JsonElement, capacity: Int = VIEW_BACKLOG,
    block: suspend context(Raise<E>) (P) -> ViewSource<S, D>): Outcome<Flow<ViewUpdate>> {
    val decoded = try {
        ProtocolJson.decodeFromJsonElement(view.params, params)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return Outcome.Failed(WireError(WireErrorCode.InvalidParams, e.message ?: "Invalid params for ${view.name}"))
    }
    return when (val source = either { block(decoded) }) {
        is Either.Left -> Outcome.Failed(source.value.toWireError())
        is Either.Right -> Outcome.Ok(source.value.updates(view, capacity))
    }
}

/**
 * The view's revisions: a snapshot at 0, then one delta per change, each naming the revision it applies to. When more than
 * [capacity] changes wait for the collector, they are dropped and the view resets with a fresh snapshot.
 */
@OptIn(ExperimentalAtomicApi::class)
private fun <S, D> ViewSource<S, D>.updates(view: View<*, S, D, *>, capacity: Int): Flow<ViewUpdate> = flow {
    val pending = Channel<D>(capacity)
    val lost = AtomicBoolean(false)
    val registration = subscribe { if (pending.trySend(it).isFailure) lost.store(true) }
    try {
        var revision = 0L
        emit(ViewUpdate.Snapshot(revision, ProtocolJson.encodeToJsonElement(view.snapshot, snapshot())))
        while (true) {
            val change = pending.receive()
            if (lost.exchange(false)) {
                while (pending.tryReceive().isSuccess) Unit
                emit(ViewUpdate.Snapshot(++revision, ProtocolJson.encodeToJsonElement(view.snapshot, snapshot())))
            } else {
                emit(ViewUpdate.Delta(revision, ++revision, ProtocolJson.encodeToJsonElement(view.delta, change)))
            }
        }
    } finally {
        registration.close()
        pending.close()
    }
}

const val VIEW_BACKLOG = 64
