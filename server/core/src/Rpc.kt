package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.either
import kinuvo.protocol.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException

const val MAX_PAGE = 200

/** Decodes [r]'s params for [method] and encodes what [block] returns; a raised [ServerError] or a failure becomes an error response. */
@OptIn(ExperimentalSerializationApi::class)
suspend fun <P, R> respond(r: Frame.Request, method: Method<P, R>, block: suspend context(Raise<ServerError>) (P) -> R): Frame.Response =
    respond(r, method, block) { e ->
        val mismatch = method == Api.Connect && e is MissingFieldException && "protocolVersion" in e.missingFields
        if (mismatch) ConnectError.ProtocolMismatch.toWireError() else e.toWireError()
    }

/** Like [respond] for any request type, with [E] the only errors [block] may raise; the one place a raised error becomes a [WireError]. */
suspend fun <P, R, E : ServerError> respond(
    r: Frame.Request,
    type: RequestType<P, R>,
    block: suspend context(Raise<E>) (P) -> R,
    failure: (Exception) -> WireError = Exception::toWireError,
): Frame.Response =
    try {
        val params = ProtocolJson.decodeFromJsonElement(type.params, r.params)
        either { block(params) }.fold(
            { r.failure(it) },
            { Frame.Response(r.id, ok = true, payload = ProtocolJson.encodeToJsonElement(type.result, it)) },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Frame.Response(r.id, ok = false, error = failure(e))
    }
