package kinuvo.server

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonElement
import kinuvo.protocol.WireError
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome

internal suspend fun <P, R> OperationRuntime.reply(method: RequestType<P, R>, params: P, credential: Credential, stream: String? = null): TestReply =
    when (val result = invoke(method.name, ProtocolJson.encodeToJsonElement(method.params, params), credential, stream)) {
        is Outcome.Ok -> TestReply(true, result.value)
        is Outcome.Failed -> TestReply(false, error = result.error)
    }

internal data class TestReply(val ok: Boolean, val payload: JsonElement = JsonNull,
    val error: WireError? = null)
