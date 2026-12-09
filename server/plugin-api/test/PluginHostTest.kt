package kinuvo.server.plugin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kinuvo.protocol.capability.*
import kinuvo.protocol.plugin.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlin.test.*

private class PluginHostTestFixture {
    val instance = PluginInstanceId("example.plugin", "work")
    val manifest = PluginManifest(PluginDefinition(instance.pluginId, "Example"),
        access = PluginAccess(network = setOf("server"), secrets = setOf("token")))
    var grants = PluginGrants(instance)
    val seen = mutableListOf<String>()
    val expanded = mutableListOf<Pair<PluginInstanceId, String>>()
    var redirect = false
    var responseBody = "ok"
    val http = HttpClient(MockEngine { request ->
        seen += request.url.toString()
        if (redirect) respond("", HttpStatusCode.Found, headersOf("Location", "https://outside.example/stolen"))
        else respond(responseBody)
    }) { followRedirects = true }
    val hosts = PluginHosts(http) { owner, value -> expanded += owner to value; value.replace("\${TOKEN}", "secret") }
    val host = hosts.bind(manifest, instance) { grants }

     fun close() { hosts.close(); http.close() }
}

val PluginHostTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { PluginHostTestFixture() } closeWith { close() } asContextForEach {
        test("default deny and declarations both apply before access", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertFailsWith<PluginAccessDenied> { host.http(PluginHttpRequest("server")) }
                    assertFailsWith<PluginAccessDenied> { host.secret("token") }
                    grants = PluginGrants(instance, network = mapOf("undeclared" to "https://example.org"), secrets = mapOf("other" to "do not read"))
                    assertFailsWith<PluginAccessDenied> { host.http(PluginHttpRequest("undeclared")) }
                    assertFailsWith<PluginAccessDenied> { host.secret("other") }
                    assertTrue(seen.isEmpty())
                    assertTrue(expanded.isEmpty())
                }
            }
        }

        test("grants stay within an instance and can be revoked", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    grants = PluginGrants(instance.copy(instanceId = "personal"), secrets = mapOf("token" to "\${TOKEN}"))
                    assertFailsWith<PluginAccessDenied> { host.secret("token") }
                    assertTrue(expanded.isEmpty())
                    grants = PluginGrants(instance, secrets = mapOf("token" to "\${TOKEN}"))
                    assertEquals("secret", host.secret("token"))
                    assertEquals(listOf(instance to "\${TOKEN}"), expanded)
                    grants = PluginGrants(instance)
                    assertFailsWith<PluginAccessDenied> { host.secret("token") }
                }
            }
        }

        test("endpoints are host bound and redirects never follow credentials", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    grants = PluginGrants(instance, network = mapOf("server" to "https://api.example/proxy"))
                    redirect = true
                    val response = host.http(PluginHttpRequest("server", listOf("v2", "search"), headers = mapOf("Authorization" to "Bearer token")))
                    assertEquals(302, response.status)
                    assertEquals(listOf("https://api.example/proxy/v2/search"), seen)
                    for (request in listOf(PluginHttpRequest("server", headers = mapOf("Host" to "outside.example")),
                        PluginHttpRequest("server", path = listOf("..")), PluginHttpRequest("server", method = "CONNECT"))) {
                        assertFailsWith<IllegalArgumentException> { host.http(request) }
                    }
                    assertEquals(1, seen.size)
                    grants = grants.copy(network = mapOf("server" to "file:///private/data"))
                    assertFailsWith<IllegalArgumentException> { host.http(PluginHttpRequest("server")) }
                }
            }
        }

        test("request and response sizes are bounded and paths cannot change the origin", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    grants = PluginGrants(instance, network = mapOf("server" to "https://api.example"))
                    assertFailsWith<IllegalArgumentException> {
                        host.http(PluginHttpRequest("server", body = "x".repeat(PluginHosts.MAX_BYTES + 1)))
                    }
                    assertTrue(seen.isEmpty())
                    host.http(PluginHttpRequest("server", path = listOf("https://outside.example/stolen")))
                    assertEquals("api.example", io.ktor.http.Url(seen.single()).host)
                    responseBody = "x".repeat(PluginHosts.MAX_BYTES + 1)
                    assertFailsWith<IllegalStateException> { host.http(PluginHttpRequest("server")) }
                }
            }
        }

        test("revocation during reference resolution stops the pending operation", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val entered = CompletableDeferred<Unit>()
                    val resume = CompletableDeferred<Unit>()
                    val runtime = PluginHosts(http) { _, value -> entered.complete(Unit); resume.await(); value }
                    try {
                        grants = PluginGrants(instance, network = mapOf("server" to "https://api.example"))
                        val pending = async { runCatching { runtime.bind(manifest, instance) { grants }.http(PluginHttpRequest("server")) } }
                        entered.await()
                        grants = PluginGrants(instance)
                        resume.complete(Unit)
                        assertIs<PluginAccessDenied>(pending.await().exceptionOrNull())
                        assertTrue(seen.isEmpty())
                    } finally { runtime.close() }
                }
            }
        }
    }
}
