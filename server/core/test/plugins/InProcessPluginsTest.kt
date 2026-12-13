package kinuvo.server.plugins

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginDefinition
import kinuvo.protocol.plugin.PluginHttpRequest
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.settings.SettingsField
import kinuvo.protocol.settings.SettingsFieldType
import kinuvo.protocol.settings.SettingsSchema
import kinuvo.server.plugin.Notification
import kinuvo.server.plugin.PluginHosts
import kinuvo.server.ServerResources
import kotlinx.coroutines.CancellationException
import kinuvo.server.plugin.format2.*
import kotlin.test.*

private class Recorder(id: String = "test.recorder") : Plugin {
    val received = mutableListOf<Message>()
    val outcomes = mutableListOf<String>()
    var probe: suspend (Ports) -> Unit = {}
    override val manifest = Manifest(PluginDefinition(id, "Recorder"), listOf(Contribution.Service(ServiceKind.Notifications, "recorder")),
        SettingsSchema(listOf(SettingsField("url", "URL", SettingsFieldType.Url), SettingsField("token", "Token", sensitive = true), SettingsField("tone", "Tone"))),
        PluginAccess(network = setOf("url"), secrets = setOf("token")))

    override suspend fun handle(message: Envelope, call: Call) = message.answer { payload ->
        received += payload
        if (payload is Notify) probe(Ports(call))
        Done
    }
}

private class InProcessPluginsTestFixture {
    val requests = mutableListOf<String>()
    val http = HttpClient(MockEngine { request -> requests += "${request.url} ${request.headers["Authorization"]}"; respond("ok") })
    val hosts = PluginHosts(http) { _, value -> value.replace("\${TOKEN}", "resolved") }
    val plugin = Recorder()
    val tier = InProcessPlugins(listOf(plugin))
    val notifier = tier.services(ServiceKind.Notifications).single()

    fun close() { hosts.close(); http.close() }
}

val InProcessPluginsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { InProcessPluginsTestFixture() } closeWith { close() } asContextForEach {
        test("sends lifecycle messages and service calls with plain settings", testConfig = TestConfig.testScope(true)) {
            with(it) {
                tier.activate()
                notifier.notifier(mapOf("url" to "https://example.org", "token" to "t", "tone" to "calm"), hosts).send(Notification("Hi", ""))
                tier.release(AgentId("kai"))
                tier.shutdown()
                assertEquals(listOf(Activate, Notify(Notification("Hi", ""), mapOf("tone" to "calm")), Release(AgentId("kai")), Shutdown), plugin.received)
            }
        }

        test("ports reach only what the options bind", testConfig = TestConfig.testScope(true)) {
            with(it) {
                plugin.probe = { ports ->
                    plugin.outcomes += ports.secret("token") ?: "unbound"
                    plugin.outcomes += ports.http(PluginHttpRequest("url", listOf("send"), headers = mapOf("Authorization" to "Bearer x"))).body
                    plugin.outcomes += assertFailsWith<PortRefused> { ports.secret("password") }.resource
                    plugin.outcomes += assertFailsWith<PortRefused> { ports.http(PluginHttpRequest("other")) }.message!!
                }
                notifier.notifier(mapOf("url" to "https://example.org", "token" to "\${TOKEN}"), hosts).send(Notification("Hi", ""))
                notifier.notifier(emptyMap(), hosts).also { plugin.probe = { ports -> plugin.outcomes += ports.secret("token") ?: "unbound" } }.send(Notification("Hi", ""))
                assertEquals(listOf("resolved", "ok", "secret password", "No access to network other", "unbound"), plugin.outcomes)
                assertEquals(listOf("https://example.org/send Bearer x"), requests)
            }
        }

        test("plugin failures reach the caller and lifecycle calls have no ports", testConfig = TestConfig.testScope(true)) {
            with(it) {
                plugin.probe = { error("boom") }
                assertEquals("boom", assertFailsWith<IllegalStateException> { notifier.notifier(emptyMap(), hosts).send(Notification("Hi", "")) }.message)
                val failing = object : Plugin by plugin {
                    override suspend fun handle(message: Envelope, call: Call) =
                        message.result(Done).also { Ports(call).http(PluginHttpRequest("url")) }
                }
                assertFailsWith<PortRefused> { InProcessPlugins(listOf(failing)).activate() }
            }
        }

        test("shutdown reaches every plugin and the closer when one is cancelled", testConfig = TestConfig.testScope(true)) {
            with(it) {
                val cancelling = object : Plugin by Recorder("test.cancelling") {
                    override suspend fun handle(message: Envelope, call: Call): Envelope =
                        if (message.payload == Shutdown) throw CancellationException("cancelled") else message.result(Done)
                }
                var closed = false
                val resources = ServerResources(emptyList(), InProcessPlugins(listOf(cancelling, plugin))) { closed = true }
                assertFailsWith<CancellationException> { resources.close() }
                assertEquals(listOf<Message>(Shutdown), plugin.received)
                assertTrue(closed)
            }
        }

        test("rejects duplicate plugins and services") {
            assertFailsWith<IllegalArgumentException> { InProcessPlugins(listOf(Recorder(), Recorder())) }
            assertFailsWith<IllegalArgumentException> { InProcessPlugins(listOf(Recorder("a"), Recorder("b"))).services(ServiceKind.Notifications) }
        }
    }
}
