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
        val response = Frame.Response("1", ok = false, error = error)
        assertEquals(response, ProtocolJson.decodeFromString(Frame.serializer(), ProtocolJson.encodeToString(Frame.serializer(), response)))
    }

    test("an older peers plain string still reads as an error") {
        val mismatch = ProtocolJson.decodeFromString(Frame.serializer(), """{"type":"res","id":"1","ok":false,"error":"${ProtocolVersion.Mismatch}"}""")
        assertEquals(WireError(WireErrorCode.ProtocolMismatch, ProtocolVersion.Mismatch), (mismatch as Frame.Response).error)
        val other = ProtocolJson.decodeFromString(Frame.serializer(), """{"type":"res","id":"1","ok":false,"error":"No agent"}""")
        assertEquals(WireError(WireErrorCode.Internal, "No agent"), (other as Frame.Response).error)
    }

    test("a forbidden says why in its data") {
        val management = WireError(WireErrorCode.Forbidden, "No", buildJsonObject { put("reason", WireErrorReason.Management) })
        assertEquals(WireErrorReason.Management, management.reason)
        assertNull(WireError(WireErrorCode.Forbidden, "No").reason)
        assertNull(WireError(WireErrorCode.Forbidden, "No", JsonPrimitive("main")).reason)
    }
}
