package kinuvo.server

import kinuvo.sources.system

import kinuvo.sources.Sources

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.format2.*
import kinuvo.server.plugin.format2.Call
import kinuvo.server.plugin.deleteTree
import kinuvo.server.plugin.readTextOrNull
import kinuvo.harness.builtin.*
import kinuvo.server.store.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.service.*
import kinuvo.protocol.settings.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import arrow.core.raise.either
import kinuvo.server.plugin.Notification
import kinuvo.server.plugin.PluginHosts
import kinuvo.server.plugins.InProcessPlugins
import kinuvo.app.settings.ProviderSettingsForm
import kinuvo.app.settings.testParams
import kinuvo.testing.fixedSources
import kinuvo.testing.testSources
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlin.test.*
import kotlin.uuid.Uuid

private class ServiceSettingsTestFixture {
    val files = AgentFiles(Path(SystemTemporaryDirectory, "service-settings-${Uuid.random()}"))
    var configured = 0
    var sentOptions = emptyMap<String, String>()
    val schema = SettingsSchema(listOf(
        SettingsField("topic", "Topic", required = true),
        SettingsField("password", "Password", sensitive = true),
        SettingsField("tokenCount", "Token count", SettingsFieldType.Integer),
        SettingsField("url", "Server URL", SettingsFieldType.Url, defaultValue = "https://example.org"),
        SettingsField("enabled", "Enabled", SettingsFieldType.Boolean),
        SettingsField("format", "Format", SettingsFieldType.Choice, choices = listOf("text", "json")),
    ))
    inner class PluginFixture(id: String, vararg services: String) : Plugin {
        override val manifest = Manifest(PluginDefinition(id, "Test"),
            services.map { Contribution.Service(ServiceKind.Notifications, it, "Provider $it") }, schema, PluginAccess(secrets = setOf("password")))
        override suspend fun handle(message: Envelope, call: Call) = message.answer { payload ->
            if (payload is Notify) {
                configured++
                sentOptions = payload.settings + listOfNotNull(Ports(call).secret("password")?.let { "password" to it })
            }
            Done
        }
    }
    val plugin = PluginFixture("test.servicesettingstest.1", "first", "second")

    /** The options the plugin's installation holds, where service settings save them. */
    fun options() = files.config().plugins.installations.singleOrNull()?.options.orEmpty()

    fun cleanup() = deleteTree(files.home)

    val other = PluginFixture("test.servicesettingstest.2", "third")

    /** The options [pluginId]'s default installation holds. */
    fun options(pluginId: String) = files.config().plugins.installations.firstOrNull { it.instance == PluginInstanceId(pluginId) }?.options.orEmpty()

    /** Allows [plugin]'s default installation what it requests, as an admin does before the first test. */
    fun approve(server: ServerSettings) = either<PluginError, PluginInstallation> {
        server.installations.approve(ApprovePluginParams(PluginInstanceId(plugin.manifest.plugin.id), plugin.manifest.access))
    }.getOrNull()!!

    suspend fun settings(plugins: List<Plugin> = listOf(plugin), sources: Sources = Sources.system(), block: suspend (ServerSettings) -> Unit) {
        val installation = ServerInstallation.assemble(files, inProcess = plugins, sources = sources, database = inMemoryDatabase)
        try { block(installation.settings) } finally { installation.resources.close() }
    }
}

val ServiceSettingsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServiceSettingsTestFixture() } closeWith { cleanup() } asContextForEach {
        test("discovers schema and masks declared secrets without activating", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    files.saveServiceConfig(ServiceKind.Notifications, ServiceSettings("first", mapOf("topic" to "news", "password" to "hidden", "tokenCount" to "7")))
                    settings { server ->
                        val setup = server.serviceSetup(ServiceKind.Notifications)
                        assertEquals(listOf("Provider first", "Provider second"), setup.providers.map { it.name })
                        assertEquals(schema, setup.providers.first().schema)
                        assertEquals(mapOf("topic" to "news", "password" to KnowledgeSettings.SECRET, "tokenCount" to "7"), setup.settings.options)
                        assertEquals(setOf("password"), setup.configuredSecrets)
                        assertEquals(0, configured)
                    }
                }
            }
        }

        test("keeps whether notifications are pushed", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    settings { server ->
                        assertTrue(server.pushNotifications)
                        server.saveServiceOrThrow(ServiceKind.Notifications, ServiceSettings(push = false))
                        assertFalse(server.serviceSetup(ServiceKind.Notifications).settings.push)
                        assertFalse(server.pushNotifications)
                        server.saveServiceOrThrow(ServiceKind.Notifications, ServiceSettings("first", mapOf("topic" to "news"), push = false))
                        assertEquals(ServiceSettings("first", push = false), files.serviceConfig(ServiceKind.Notifications))
                        assertEquals(mapOf("topic" to "news"), options())
                    }
                }
            }
        }

        test("saves and tests explicit secret changes without persisting operations", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val kind = ServiceKind.Notifications
                    settings { server ->
                        approve(server)
                        fun save(update: SecretUpdate) = server.saveServiceOrThrow(kind, ServiceSettings("first", mapOf("topic" to "news")), mapOf("password" to update))
                        save(SecretUpdate.Replace("initial"))
                        save(SecretUpdate.Keep)
                        assertEquals("initial", options()["password"])
                        assertEquals(0, configured)
                        assertNull(options()["url"])
                        assertEquals("Sent", server.testService(TestServiceParams(kind, ServiceSettings("first", mapOf("topic" to "draft")),
                            secretUpdates = mapOf("password" to SecretUpdate.Replace("temporary")))).summary)
                        assertEquals("temporary", sentOptions["password"])
                        assertEquals("https://example.org", sentOptions["url"])
                        assertEquals("initial", options()["password"])
                        assertEquals("Sent", server.testService(TestServiceParams(kind, secretUpdates = mapOf("password" to SecretUpdate.Replace("test-only")))).summary)
                        assertEquals("test-only", sentOptions["password"])
                        save(SecretUpdate.Remove)
                        assertFalse("password" in options())
                        assertTrue(server.serviceSetup(kind).configuredSecrets.isEmpty())
                        assertFalse(files.serverConfig.readTextOrNull().orEmpty().contains("secretUpdates"))
                    }
                }
            }
        }

        test("migrates saved options into an approved installation, and a narrowed approval refuses the secret", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    files.saveServiceConfig(ServiceKind.Notifications, ServiceSettings("first", mapOf("topic" to "news", "password" to "pw")))
                    settings { server ->
                        val instance = PluginInstanceId(plugin.manifest.plugin.id)
                        assertEquals(ServiceSettings("first"), files.serviceConfig(ServiceKind.Notifications))
                        assertEquals(PluginAccess(secrets = setOf("password")), server.installations.installed(instance)?.approved)
                        server.notifier()!!.send(Notification("Hi", ""))
                        assertEquals("pw", sentOptions["password"])
                        either<PluginError, Unit> { server.installations.approve(ApprovePluginParams(instance, PluginAccess())) }
                        assertEquals("No access to secret password", assertFailsWith<IllegalStateException> { server.notifier()!!.send(Notification("Hi", "")) }.message)
                        assertEquals(2, configured)
                    }
                    settings { server -> assertEquals(PluginAccess(), server.installations.installed(PluginInstanceId(plugin.manifest.plugin.id))?.approved) }
                }
            }
        }

        test("credentials cannot move between installations, and kept ones come from the picked one", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val kind = ServiceKind.Notifications
                    files.saveServiceConfig(kind, ServiceSettings("first", mapOf("topic" to "news", "password" to "first-only")))
                    settings(listOf(plugin, other)) { server ->
                        val draft = ServiceSettings("third", mapOf("topic" to "news"))
                        server.saveServiceOrThrow(kind, draft, mapOf("password" to SecretUpdate.Keep))
                        assertFalse("password" in options(other.manifest.plugin.id))
                        assertFailsWith<IllegalArgumentException> { server.saveServiceOrThrow(kind, draft.copy(options = draft.options + ("password" to KnowledgeSettings.SECRET))) }
                        server.saveServiceOrThrow(kind, ServiceSettings("second", mapOf("topic" to "news")), mapOf("password" to SecretUpdate.Keep))
                        assertEquals("first-only", options(plugin.manifest.plugin.id)["password"])
                        assertEquals("second", files.serviceConfig(kind).provider)
                    }
                }
            }
        }

        test("selecting a saved installation tests its saved host and key", testConfig = TestConfig.testScope(true)) {
            with(it) {
                settings(sources = it.testScope.testSources()) { server ->
                    val instance = PluginInstanceId(plugin.manifest.plugin.id, "work")
                    either<PluginError, PluginInstallation> {
                        server.installations.install(InstallPluginParams(instance, mapOf("topic" to "work", "url" to "https://private.example"),
                            mapOf("password" to SecretUpdate.Replace("private-key")), plugin.manifest.access))
                    }.getOrNull()!!
                    val form = ProviderSettingsForm(server.serviceSetup(ServiceKind.Notifications)).select("first/work")
                    assertEquals("https://private.example", form.value("url"))
                    assertTrue(form.configured("password"))
                    assertEquals("", form.value("password"))
                    assertEquals("Sent", server.testService(form.testParams(ServiceKind.Notifications)).summary)
                    assertEquals("https://private.example", sentOptions["url"])
                    assertEquals("private-key", sentOptions["password"])
                    server.saveServiceOrThrow(ServiceKind.Notifications, form.settings(), form.secretUpdates())
                    assertEquals("https://private.example", server.serviceSetup(ServiceKind.Notifications).settings.options["url"])
                }
            }
        }

        test("changed hosts cannot test or save kept secrets", testConfig = TestConfig.testScope(true)) {
            with(it) {
                val networked = object : Plugin by plugin {
                    override val manifest = plugin.manifest.copy(access = plugin.manifest.access.copy(network = setOf("url")))
                }
                settings(listOf(networked), sources = it.testScope.testSources()) { server ->
                    val kind = ServiceKind.Notifications
                    val saved = ServiceSettings("first", mapOf("topic" to "news", "url" to "https://private.example"))
                    server.saveServiceOrThrow(kind, saved, mapOf("password" to SecretUpdate.Replace("private-key")))
                    either<PluginError, PluginInstallation> {
                        server.installations.approve(ApprovePluginParams(PluginInstanceId(plugin.manifest.plugin.id), networked.manifest.access))
                    }.getOrNull()!!
                    for (draftOptions in listOf(mapOf("topic" to "news"), saved.options + ("url" to "https://other.example"))) {
                        val draft = saved.copy(options = draftOptions)
                        val keep = mapOf("password" to SecretUpdate.Keep)
                        assertEquals("Re-enter secrets when changing connection settings", server.testService(TestServiceParams(kind, draft, secretUpdates = keep)).error)
                        assertFailsWith<IllegalArgumentException> { server.saveServiceOrThrow(kind, draft, keep) }
                        assertEquals("https://private.example", options()["url"])
                        assertEquals("private-key", options()["password"])
                        assertEquals(0, configured)
                    }
                    assertEquals("Sent", server.testService(TestServiceParams(kind)).summary)
                    assertEquals("private-key", sentOptions["password"])
                    val changed = saved.copy(options = saved.options + ("url" to "https://other.example"))
                    server.saveServiceOrThrow(kind, changed, mapOf("password" to SecretUpdate.Replace("new-key")))
                    assertEquals("https://other.example", options()["url"])
                    assertEquals("new-key", options()["password"])
                }
            }
        }

        test("interleaved service saves commit options and selection together") {
            with(it) {
                val sources = fixedSources()
                val http = HttpClient(MockEngine { error("No request expected") })
                val hosts = PluginHosts(http)
                val commits = mutableListOf<ServerConfig>()
                var afterCommit: () -> Unit = {}
                try {
                    val server = FileServerSettings(files, files.home, fileStoreOverMemory(files, sources), emptyList(), Secrets(), hosts,
                        InProcessPlugins(listOf(plugin)), sources, updateConfig = { transform ->
                            files.updateConfig(transform)
                            commits += files.config()
                            afterCommit()
                        })
                    val a = ServiceSettings("first", mapOf("topic" to "a"), push = false)
                    val b = ServiceSettings("second", mapOf("topic" to "b"), push = true)
                    commits.clear()
                    afterCommit = {
                        afterCommit = {}
                        server.saveServiceOrThrow(ServiceKind.Notifications, b)
                    }
                    server.saveServiceOrThrow(ServiceKind.Notifications, a)
                    assertEquals(listOf(a, b), commits.map { config ->
                        config.notifications.copy(options = config.plugins.installations.single().options)
                    })
                    assertEquals(b, server.serviceSetup(ServiceKind.Notifications).settings)
                } finally {
                    hosts.close()
                    http.close()
                }
            }
        }

        test("testing needs approval, even for a draft of a provider that isn't installed", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val kind = ServiceKind.Notifications
                    settings { server ->
                        val draft = TestServiceParams(kind, ServiceSettings("first", mapOf("topic" to "news")), secretUpdates = mapOf("password" to SecretUpdate.Replace("pw")))
                        assertEquals(ServiceAccess(PluginInstanceId(plugin.manifest.plugin.id), plugin.manifest.access), server.serviceSetup(kind).access["first"])
                        assertEquals("No access to secret password", server.testService(draft).error)
                        server.saveServiceOrThrow(kind, draft.settings!!, draft.secretUpdates)
                        assertEquals(PluginAccess(), server.installations.approved(PluginInstanceId(plugin.manifest.plugin.id)))
                        assertEquals("No access to secret password", server.testService(TestServiceParams(kind)).error)
                        approve(server)
                        assertEquals(PluginAccess(), server.serviceSetup(kind).access.getValue("first").pending)
                        assertEquals("Sent", server.testService(TestServiceParams(kind)).summary)
                        assertEquals("pw", sentOptions["password"])
                    }
                }
            }
        }

        test("explicit keep preserves secret references", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val kind = ServiceKind.Notifications
                    val reference = "\${pass://Kinuvo/Notifications/password}"
                    files.saveServiceConfig(kind, ServiceSettings("first", mapOf("topic" to "news", "password" to reference)))
                    settings { server ->
                        assertEquals(reference, server.serviceSetup(kind).settings.options["password"])
                        server.saveServiceOrThrow(kind, ServiceSettings("first", mapOf("topic" to "updated")), mapOf("password" to SecretUpdate.Keep))
                        assertEquals(reference, options()["password"])
                        assertEquals(0, configured)
                    }
                }
            }
        }

        test("rejects invalid settings before saving or starting resources", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    settings { server ->
                        for (options in listOf(emptyMap(), mapOf("topic" to "news", "extra" to "x"), mapOf("topic" to "news", "url" to "file:///tmp/x"),
                            mapOf("topic" to "news", "enabled" to "yes"), mapOf("topic" to "news", "tokenCount" to "many"), mapOf("topic" to "news", "format" to "xml"))) {
                            assertFailsWith<IllegalArgumentException> { server.saveServiceOrThrow(ServiceKind.Notifications, ServiceSettings("first", options)) }
                        }
                        assertFailsWith<IllegalArgumentException> {
                            server.saveServiceOrThrow(ServiceKind.Notifications, ServiceSettings("first", mapOf("topic" to "news")), mapOf("topic" to SecretUpdate.Replace("private")))
                        }
                        assertNull(files.serverConfig.readTextOrNull())
                        assertEquals(0, configured)
                    }
                }
            }
        }

        test("duplicate provider ids fail during assembly", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val duplicate = PluginFixture("test.servicesettingstest.2", "same", "same")
                    assertFailsWith<IllegalArgumentException> { ServerInstallation.assemble(files, inProcess = listOf(duplicate), sources = Sources.system(), database = inMemoryDatabase) }
                }
            }
        }

        test("interpolated urls are saved and passed to providers without resolving references", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val kind = ServiceKind.Notifications
                    settings { server ->
                        approve(server)
                        for (url in listOf("\${SERVICE_URL}/proxy", "https://\${SERVICE_HOST}/proxy", "\${pass://Kinuvo/Notifications/url}/proxy")) {
                            val draft = ServiceSettings("first", mapOf("topic" to "news", "url" to url))
                            server.saveServiceOrThrow(kind, draft)
                            assertEquals(url, options()["url"])
                            assertEquals(0, configured)
                        }
                        assertEquals("Sent", server.testService(TestServiceParams(kind)).summary)
                        assertEquals("\${pass://Kinuvo/Notifications/url}/proxy", sentOptions["url"])
                    }
                }
            }
        }

        test("default urls stay implicit unless explicitly configured", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val kind = ServiceKind.Notifications
                    settings { server ->
                        approve(server)
                        val draft = ServiceSettings("first", mapOf("topic" to "news", "url" to ""))
                        server.saveServiceOrThrow(kind, draft)
                        assertFalse("url" in options())
                        assertEquals("Sent", server.testService(TestServiceParams(kind)).summary)
                        assertEquals("https://example.org", sentOptions["url"])
                        assertFalse("url" in options())
                        server.saveServiceOrThrow(kind, draft.copy(options = draft.options + ("url" to "https://example.org")))
                        assertEquals("https://example.org", options()["url"])
                    }
                }
            }
        }
    }
}
