package kinuvo.server

import kotlinx.serialization.SerializationException
import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.protocol.*
import kinuvo.protocol.operation.Unary
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.MissingFieldException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

const val MAX_PAGE = 200

private val log = KotlinLogging.logger("kinuvo.server.rpc")

/** Decodes [r]'s params for [method] and encodes what [block] returns; a raised [ServerError] or a failure becomes an error response. */
@OptIn(ExperimentalSerializationApi::class)
suspend fun <P, R> respond(r: Frame.Request, method: Method<P, R>, block: suspend context(Raise<ServerError>) (P) -> R): Frame.Response =
    try {
        val params = ProtocolJson.decodeFromJsonElement(method.params, r.params)
        either { block(params) }.fold(
            { r.failure(it) },
            { Frame.Response(r.id, ok = true, payload = ProtocolJson.encodeToJsonElement(method.result, it)) },
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val mismatch = method == Api.Connect && e is MissingFieldException && "protocolVersion" in e.missingFields
        Frame.Response(r.id, ok = false, error = if (mismatch) ConnectError.ProtocolMismatch.toWireError() else e.toWireError())
    }

/**
 * Answers [r] with [operation], one phase at a time: params that don't decode are `invalid_params`, a raised [E] is sent
 * by its code, and a `require` in [block] is `invalid_params` with its message (ADR 0031). Anything else, including a
 * [ServerException] the operation doesn't declare or stored data that doesn't decode, is `internal` with only a trace id.
 */
suspend fun <P, R, E : ServerError> respond(
    r: Frame.Request,
    operation: Unary<P, R, E>,
    traceId: () -> String = { Uuid.random().toString() },
    logFailure: (Throwable, String) -> Unit = { e, message -> log.error(e) { message } },
    block: suspend context(Raise<E>) (P) -> R,
): Frame.Response {
    fun internal(e: Exception): Frame.Response {
        val id = traceId()
        logFailure(e, "${operation.name} failed (trace $id)")
        return Frame.Response(r.id, ok = false, error = WireError(WireErrorCode.Internal, "The Server failed (trace $id)", buildJsonObject { put("traceId", id) }))
    }
    val params = try {
        ProtocolJson.decodeFromJsonElement(operation.params, r.params)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return Frame.Response(r.id, ok = false, error = WireError(WireErrorCode.InvalidParams, e.message.takeUnless { operation.sensitive } ?: "Invalid params for ${operation.name}"))
    }
    val outcome: Either<E, R> = try {
        either { block(params) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: SerializationException) {
        return internal(e)
    } catch (e: IllegalArgumentException) {
        return Frame.Response(r.id, ok = false, error = WireError(WireErrorCode.InvalidParams, e.message ?: "Invalid params for ${operation.name}"))
    } catch (e: Exception) {
        return internal(e)
    }
    return outcome.fold({ r.failure(it) }) { result ->
        try {
            Frame.Response(r.id, ok = true, payload = ProtocolJson.encodeToJsonElement(operation.result, result))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            internal(e)
        }
    }
}
