package kinuvo.protocol.settings

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.service.SaveServiceParams
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.service.ServiceSettings
import kinuvo.protocol.service.ServiceSetup
import kotlin.test.*

val SettingsSchemaTest by testSuite {
    test("unknown field types do not prevent discovering other providers") {
        val response = """{"kind":"Search","settings":{"provider":"future"},"providers":[
            {"id":"future","schema":{"version":2,"fields":[{"key":"timeout","label":"Timeout","type":"Duration","unit":"seconds"}]}},
            {"id":"ready","schema":{"fields":[{"key":"url","label":"URL","type":"Url"}]}}
        ]}"""
        val setup = ProtocolJson.decodeFromString(ServiceSetup.serializer(), response)
        assertEquals("Duration", setup.providers.first().schema.fields.single().type.value)
        assertFalse(setup.providers.first().schema.supported)
        assertTrue(setup.providers.last().schema.supported)
        assertEquals(setup, ProtocolJson.decodeFromString(ServiceSetup.serializer(), ProtocolJson.encodeToString(ServiceSetup.serializer(), setup)))
    }

    test("credential changes round trip") {
        val request = SaveServiceParams(ServiceKind.Search, ServiceSettings("search"), mapOf(
            "one" to SecretUpdate.Keep, "two" to SecretUpdate.Replace("\${API_KEY}"), "three" to SecretUpdate.Remove))
        assertEquals(request, ProtocolJson.decodeFromString(SaveServiceParams.serializer(), ProtocolJson.encodeToString(SaveServiceParams.serializer(), request)))

    }
}
