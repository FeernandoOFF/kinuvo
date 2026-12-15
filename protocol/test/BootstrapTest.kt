package kinuvo.protocol

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.BrowserSessionParams
import kotlinx.serialization.SerializationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val BootstrapTest by testSuite {
    test("HTTP bootstrap requires an explicit catalog major") {
        assertFailsWith<SerializationException> { ProtocolJson.decodeFromString(BootstrapParams.serializer(), """{"device":"old"}""") }
        val params = BootstrapParams("phone", pairingCode = "123456", timeZone = "Europe/Dublin")
        assertEquals(params, ProtocolJson.decodeFromString(BootstrapParams.serializer(), ProtocolJson.encodeToString(BootstrapParams.serializer(), params)))
    }
    test("browser exchange requires an explicit catalog major") {
        assertFailsWith<SerializationException> { ProtocolJson.decodeFromString(BrowserSessionParams.serializer(), """{"device":"old"}""") }
        val params = BrowserSessionParams("browser", pairingCode = "123456")
        assertEquals(params, ProtocolJson.decodeFromString(BrowserSessionParams.serializer(), ProtocolJson.encodeToString(BrowserSessionParams.serializer(), params)))
    }
}
