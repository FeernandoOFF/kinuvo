package kinuvo.server

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.protocol.*
import kinuvo.protocol.runtime.Outcome
import kotlinx.serialization.json.JsonElement
import kinuvo.protocol.operation.Unary
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.uuid.Uuid

const val MAX_PAGE = 200

private val log = KotlinLogging.logger("kinuvo.server.rpc")

/**
 * Answers [input] with [operation], one phase at a time: params that don't decode are `invalid_params`, and an [E] is sent by
 * its code, whether raised or thrown in a [ServerException] by a contract that can only throw. Anything else [block] or
 * encoding the result throws, `require` and stored data that doesn't decode included, is `internal` with only a trace id,
 * logged with that id. Validation a caller should see is a declared error.
 */
suspend fun <P, R, E : ServerError> respond(
    input: JsonElement,
    operation: Unary<P, R, E>,
    traceId: () -> String = { Uuid.random().toString() },
    logFailure: (Throwable, String) -> Unit = { e, message -> log.error(e) { message } },
    block: suspend context(Raise<E>) (P) -> R,
): Outcome<JsonElement> {
    fun internal(e: Exception): Outcome<JsonElement> {
        val id = traceId()
        logFailure(e, "${operation.name} failed (trace $id)")
        return Outcome.Failed(WireError(WireErrorCode.Internal, "The Server failed (trace $id)", buildJsonObject { put("traceId", id) }))
    }
    val params = try {
        ProtocolJson.decodeFromJsonElement(operation.params, input)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return Outcome.Failed(WireError(WireErrorCode.InvalidParams, e.message.takeUnless { operation.sensitive } ?: "Invalid params for ${operation.name}"))
    }
    val outcome: Either<E, R> = try {
        either { block(params) }
    } catch (e: CancellationException) {
        throw e
    } catch (e: ServerException) {
        return if (operation.errors.declares(e.error)) Outcome.Failed(e.error.toWireError()) else internal(e)
    } catch (e: Exception) {
        return internal(e)
    }
    return outcome.fold({ Outcome.Failed(it.toWireError()) }) { result ->
        try {
            Outcome.Ok(ProtocolJson.encodeToJsonElement(operation.result, result))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            internal(e)
        }
    }
}
