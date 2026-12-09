package kinuvo.plugins.ntfy

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.Notifier
import kinuvo.server.plugin.PluginGrants
import kinuvo.server.plugin.PluginHosts
import kinuvo.server.plugin.instance
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kinuvo.server.plugin.Notification
import kotlin.test.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
private class NtfyTestFixture {
    val hosts = mutableListOf<PluginHosts>()
    val requests = mutableListOf<Triple<String, String?, String>>()
    var status = HttpStatusCode.OK
    val http = HttpClient(MockEngine { req ->
        requests += Triple(req.url.toString(), req.headers[HttpHeaders.Authorization], (req.body as TextContent).text)
        respond("{}", status)
    })
    val expand: suspend (String) -> String = { if (it == "\${pass://Kinuvo/ntfy/token}") "tk_1" else it }
    val ntfy = ntfy(mapOf("topic" to "kinuvo-x7"), expand)

     fun close() { hosts.forEach { it.close() }; http.close() }

    fun ntfy(options: Map<String, String>, expand: suspend (String) -> String = { it }): Notifier {
        val plugin = NtfyPlugin()
        val provider = plugin.notifications.single()
        provider.checkOptions(options)
        val effective = provider.effectiveOptions(options)
        val runtime = PluginHosts(http) { _, value -> expand(value) }.also { hosts += it }
        val grants = PluginGrants(plugin.instance,
            network = effective.filterKeys { it in provider.hostAccess.network },
            secrets = effective.filterKeys { it in provider.hostAccess.secrets })
        return provider.configured(effective, runtime.bind(plugin.manifest, plugin.instance) { grants })
    }
}

val NtfyTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { NtfyTestFixture() } closeWith { close() } asContextForEach {
        test("publishes to the topic", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    ntfy.send(Notification("Kai needs an Approval", "shell: rm -rf build", AgentId("kai"), SessionId("20261005-1200-ab12"), urgent = true))
                    assertEquals(Triple("https://ntfy.sh", null, """{"topic":"kinuvo-x7","title":"Kai needs an Approval","message":"shell: rm -rf build","priority":4,""" +
                        """"click":"kinuvo://chat/kai/20261005-1200-ab12","actions":[{"action":"view","label":"Open in Kinuvo","url":"kinuvo://chat/kai/20261005-1200-ab12"}]}"""), requests.last())

                    ntfy(mapOf("topic" to "kinuvo-x7", "url" to "https://ntfy.home/", "token" to "\${pass://Kinuvo/ntfy/token}"), expand).send(Notification("Kai replied", ""))
                    assertEquals("https://ntfy.home" to "Bearer tk_1", requests.last().let { it.first to it.second })
                    assertContains(requests.last().third, """"message":"Kai replied","priority":3""")
                }
            }
        }

        test("reports failures and missing topics", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    status = HttpStatusCode.Forbidden
                    assertFailsWith<IllegalStateException> { ntfy.send(Notification("t", "b")) }
                    assertFailsWith<IllegalArgumentException> { ntfy(emptyMap()) }
                }
            }
        }

        test("validates interpolated urls before sending credentials", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val options = mapOf("topic" to "kinuvo-test", "token" to "secret", "url" to "\${NOTIFY_URL}/proxy")
                    ntfy(options) { it.replace("\${NOTIFY_URL}", "https://notify.example.org") }.send(Notification("Test", ""))
                    assertEquals("https://notify.example.org/proxy", requests.single().first)
                    assertFailsWith<IllegalArgumentException> {
                        ntfy(options) { it.replace("\${NOTIFY_URL}", "file:///tmp") }.send(Notification("Test", ""))
                    }
                    assertEquals(1, requests.size)
                }
            }
        }
    }
}
