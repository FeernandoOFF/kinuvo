package kinuvo.server.jvm

import kinuvo.testing.server.inMemoryDatabase
import kinuvo.sources.Sources
import kinuvo.sources.system

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.Secrets
import kinuvo.server.store.*
import kinuvo.plugins.firecrawl.FirecrawlPlugin
import kinuvo.plugins.ntfy.NtfyPlugin
import kinuvo.protocol.capability.*
import kinuvo.protocol.knowledge.*
import arrow.core.raise.either
import kinuvo.protocol.plugin.*
import kinuvo.protocol.service.*
import kinuvo.protocol.settings.*
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.test.*
import kinuvo.server.ServerInstallation

private class ServicePluginSettingsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

/** The options [pluginId]'s default installation holds, where service settings save them. */
private fun AgentFiles.installed(pluginId: String) = config().plugins.installations.single { it.instance == PluginInstanceId(pluginId) }.options

val ServicePluginSettingsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServicePluginSettingsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("native notifications use host bound configuration without eager resolution") {
            with(it) {
                val received = CompletableDeferred<Pair<String?, String>>()
                val http = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
                    routing { post("/notify") {
                        received.complete(call.request.headers["Authorization"] to call.receiveText())
                        call.respondText("{}")
                    } }
                }.start(wait = false)
                val home = temporaryDirectories.create("plugin-host-notifications").toFile()
                val files = AgentFiles(Path(home.path))
                val installation = ServerInstallation.assemble(files, inProcess = listOf(NtfyPlugin()), sources = Sources.system(), database = inMemoryDatabase)
                try {
                    val settings = installation.settings
                    settings.saveServiceOrThrow(ServiceKind.Notifications,
                        ServiceSettings("ntfy", mapOf("topic" to "\${TOPIC}", "url" to "\${NOTIFY_URL}/notify")),
                        mapOf("token" to SecretUpdate.Replace("\${NOTIFY_TOKEN}")))
                    assertNotNull(settings.notifier())
                    either<PluginError, PluginInstallation> { settings.installations.approve(ApprovePluginParams(PluginInstanceId("kinuvo.ntfy"), NtfyPlugin().manifest.access)) }
                    val port = http.engine.resolvedConnectors().single().port
                    writeAtomically(files.sharedEnv, "NOTIFY_URL=http://127.0.0.1:$port\nTOPIC=host-bound-topic\nNOTIFY_TOKEN=host-bound-token\n", private = true)
                    withTimeout(10_000) {
                        assertEquals("Sent", settings.testService(TestServiceParams(ServiceKind.Notifications, input = "hello")).summary)
                        val (token, body) = received.await()
                        assertEquals("Bearer host-bound-token", token)
                        assertContains(body, "host-bound-topic")
                        assertContains(body, "hello")
                        assertFalse(files.installed("kinuvo.ntfy").values.any { "host-bound" in it })
                    }
                } finally { installation.resources.close(); http.stop(0, 1000); home.deleteRecursively() }
            }
        }

        test("first party settings keep topics visible and defaults implicit", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = temporaryDirectories.create("service-plugin-settings").toFile()
                    val files = AgentFiles(Path(home.path))
                    val secrets = Secrets()
                    val installation = ServerInstallation.assemble(files, inProcess = listOf(NtfyPlugin(), FirecrawlPlugin()), secrets = secrets, sources = Sources.system(), database = inMemoryDatabase)
                    try {
                        val server = installation.settings
                        server.saveServiceOrThrow(ServiceKind.Notifications, ServiceSettings("ntfy", mapOf("topic" to "kinuvo-subscribe")), mapOf("token" to SecretUpdate.Replace("private-token")))
                        val setup = server.serviceSetup(ServiceKind.Notifications)
                        assertEquals(PluginInstanceId("kinuvo.ntfy"), setup.providers.single().owner)
                        assertEquals("kinuvo-subscribe", setup.settings.options["topic"])
                        assertEquals(KnowledgeSettings.SECRET, setup.settings.options["token"])
                        assertEquals(setOf("token"), setup.configuredSecrets)
                        assertFalse(setup.providers.single().schema.fields.first { it.key == "topic" }.sensitive)
                        assertEquals(mapOf("topic" to "kinuvo-subscribe", "token" to "private-token"), files.installed("kinuvo.ntfy"))

                        server.saveServiceOrThrow(ServiceKind.Search, ServiceSettings("firecrawl"), mapOf("apiKey" to SecretUpdate.Replace("private-key")))
                        assertEquals(mapOf("apiKey" to "private-key"), files.installed("kinuvo.firecrawl"))
                        val search = server.serviceSetup(ServiceKind.Search)
                        assertEquals(KnowledgeSettings.SECRET, search.settings.options["apiKey"])
                        assertEquals(setOf("apiKey"), search.configuredSecrets)
                    } finally { installation.resources.close(); home.deleteRecursively() }
                }
            }
        }
    }
}
