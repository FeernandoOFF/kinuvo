package kinuvo.protocol

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.connection.BootstrapParams
import kinuvo.protocol.connection.CatalogVersion
import kotlinx.serialization.SerializationException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val BootstrapTest by testSuite {
    test("HTTP bootstrap requires an explicit catalog major") {
        assertEquals(CatalogVersion.Current, BootstrapParams("phone").catalogMajor)
        assertFailsWith<SerializationException> { ProtocolJson.decodeFromString(BootstrapParams.serializer(), """{"device":"old"}""") }
        val params = BootstrapParams("phone", pairingCode = "123456", timeZone = "Europe/Dublin")
        assertEquals(params, ProtocolJson.decodeFromString(BootstrapParams.serializer(), ProtocolJson.encodeToString(BootstrapParams.serializer(), params)))
    }
}
