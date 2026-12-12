package kinuvo.server.plugin.format2

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginDefinition
import kinuvo.protocol.plugin.PluginFileAccess
import kinuvo.protocol.plugin.PluginHttpRequest
import kinuvo.protocol.plugin.PluginHttpResponse
import kinuvo.protocol.service.ServiceKind
import kinuvo.server.plugin.Notification
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

val Format2Test by testSuite(testConfig = TestConfig.testScope(true)) {
    test("envelopes round-trip with a type discriminator") {
        val envelopes = listOf(
            Envelope(1, Envelope.Kind.Call, Envelope.LIFECYCLE, Release(AgentId("kai"))),
            Envelope(2, Envelope.Kind.Call, Envelope.service("ntfy"), Notify(Notification("Hi", "there", AgentId("kai")), mapOf("url" to "x"))),
            Envelope(3, Envelope.Kind.Failure, Envelope.HTTP, Refused("network url")),
            Envelope(4, Envelope.Kind.Result, Envelope.LIFECYCLE, Done),
        )
        envelopes.forEach { assertEquals(it, Json.decodeFromString(Envelope.serializer(), Json.encodeToString(Envelope.serializer(), it))) }
        val payload = Json.encodeToJsonElement(Envelope.serializer(), envelopes.first()).jsonObject.getValue("payload").jsonObject
        assertEquals("release", payload.getValue("type").jsonPrimitive.content)
    }

    test("manifests reject duplicate contributions and files access") {
        val plugin = PluginDefinition("example", "Example")
        val service = Contribution.Service(ServiceKind.Search, "find")
        assertFailsWith<IllegalArgumentException> { Manifest(plugin, listOf(service, service.copy(kind = ServiceKind.Notifications))).check() }
        assertFailsWith<IllegalArgumentException> { Manifest(plugin, access = PluginAccess(files = mapOf("root" to PluginFileAccess.Read))).check() }
        Manifest(plugin, listOf(service), access = PluginAccess(network = setOf("url"))).check()
    }

    test("ports send calls and turn failures into exceptions") {
        val sent = mutableListOf<Envelope>()
        val ports = Ports { message ->
            sent += message
            when (val payload = message.payload) {
                is HttpCall -> message.result(HttpResult(PluginHttpResponse(200, emptyMap(), payload.request.network)))
                is SecretCall -> if (payload.name == "token") message.result(SecretValue(null)) else message.failure(Refused("secret ${payload.name}"))
                else -> message.failure(Failed("unexpected"))
            }
        }
        assertEquals("url", ports.http(PluginHttpRequest("url")).body)
        assertNull(ports.secret("token"))
        assertEquals("secret other", assertFailsWith<PortRefused> { ports.secret("other") }.resource)
        assertEquals(listOf(1L to Envelope.HTTP, 2L to Envelope.SECRETS, 3L to Envelope.SECRETS), sent.map { it.id to it.target })
    }

    test("answers carry failures as messages") {
        val call = Envelope(7, Envelope.Kind.Call, Envelope.service("x"), Done)
        assertEquals(call.result(Done), call.answer { Done })
        assertEquals(call.failure(Failed("boom")), call.answer { error("boom") })
    }
}
