package kinuvo.protocol

import de.infix.testBalloon.framework.core.testSuite

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertNull

val WireErrorTest by testSuite {
    test("responses carry the code message and data") {
        val error = WireError(WireErrorCode.Conflict, "Connection has live Sessions", JsonPrimitive("main"))
        assertEquals(error, ProtocolJson.decodeFromString(WireError.serializer(), ProtocolJson.encodeToString(WireError.serializer(), error)))
    }

    test("the error codec reads string refusals without a transport envelope") {
        val mismatch = "protocol_mismatch: Update both peers"
        assertEquals(WireError(WireErrorCode.ProtocolMismatch, mismatch),
            ProtocolJson.decodeFromString(WireErrorSerializer, ProtocolJson.encodeToString(JsonPrimitive.serializer(), JsonPrimitive(mismatch))))
        assertEquals(WireError(WireErrorCode.Internal, "No agent"), ProtocolJson.decodeFromString(WireErrorSerializer, "\"No agent\""))
    }

    test("a forbidden says why in its data") {
        val management = WireError(WireErrorCode.Forbidden, "No", buildJsonObject { put("reason", WireErrorReason.Management) })
        assertEquals(WireErrorReason.Management, management.reason)
        assertNull(WireError(WireErrorCode.Forbidden, "No").reason)
        assertNull(WireError(WireErrorCode.Forbidden, "No", JsonPrimitive("main")).reason)
    }
}
