package kinuvo.server

import kinuvo.protocol.Frame
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.RequestType
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.Outcome

internal suspend fun <P, R> OperationRuntime.reply(method: RequestType<P, R>, params: P, credential: Credential, stream: String? = null): Frame.Response =
    when (val result = invoke(method.name, ProtocolJson.encodeToJsonElement(method.params, params), credential, stream)) {
        is Outcome.Ok -> Frame.Response("direct", true, result.value)
        is Outcome.Failed -> Frame.Response("direct", false, error = result.error)
    }
