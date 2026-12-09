package kinuvo.protocol.model

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.ProtocolJson
import kotlin.test.*

val ImageModelTest by testSuite {
    test("output modalities round trip and old catalogs decode") {
        val model = ModelInfo("image", output = listOf("image", "text"))
        assertEquals(model, ProtocolJson.decodeFromString(ModelInfo.serializer(), ProtocolJson.encodeToString(ModelInfo.serializer(), model)))
        assertNull(ProtocolJson.decodeFromString(ModelInfo.serializer(), """{"id":"old"}""").output)
        val ref = ProviderModelRef("custom/router", "image")
        assertEquals(ref, ProtocolJson.decodeFromString(ProviderModelRef.serializer(), ProtocolJson.encodeToString(ProviderModelRef.serializer(), ref)))
    }
}
