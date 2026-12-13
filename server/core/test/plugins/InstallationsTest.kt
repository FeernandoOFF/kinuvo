package kinuvo.server.plugins

import arrow.core.Either
import arrow.core.raise.Raise
import arrow.core.raise.either
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.plugin.*
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.service.ServiceSettings
import kinuvo.protocol.settings.SecretUpdate
import kinuvo.protocol.settings.SettingsField
import kinuvo.protocol.settings.SettingsFieldType
import kinuvo.protocol.settings.SettingsSchema
import kinuvo.protocol.knowledge.KnowledgeSettings
import kinuvo.server.plugin.format2.*
import kinuvo.server.store.InstallationConfig
import kinuvo.server.store.PluginsConfig
import kinuvo.server.store.ServerConfig
import kotlin.test.*

private class Notifying : Plugin {
    override val manifest = Manifest(PluginDefinition("test.notify", "Notify"), listOf(Contribution.Service(ServiceKind.Notifications, "notify")),
        SettingsSchema(listOf(SettingsField("url", "URL", SettingsFieldType.Url, defaultValue = "https://example.org"), SettingsField("token", "Token", sensitive = true, required = true))),
        PluginAccess(network = setOf("url"), secrets = setOf("token")))

    override suspend fun handle(message: Envelope, call: Call) = message.result(Done)
}

private fun installations(config: PluginsConfig = PluginsConfig(), policy: PluginPolicy = PluginPolicy.Unrestricted): Pair<Installations, InstallationStore> {
    val store = InstallationStore.Memory(config)
    return Installations(InProcessPlugins(listOf(Notifying()), policy), store) to store
}

private fun <T> attempt(block: Raise<PluginError>.() -> T): Either<PluginError, T> = either { block() }

private val home = PluginInstanceId("test.notify")
private val work = PluginInstanceId("test.notify", "work")
private val all = PluginAccess(setOf("url"), secrets = setOf("token"))

val InstallationsTest by testSuite {
    test("installs with the approved access and masks sensitive values") {
        val (installations, _) = installations()
        val installed = attempt { installations.install(InstallPluginParams(home, secretUpdates = mapOf("token" to SecretUpdate.Replace("t")), approved = PluginAccess(setOf("url")))) }.getOrNull()!!
        assertEquals(mapOf("token" to KnowledgeSettings.SECRET), installed.values)
        assertEquals(setOf("token"), installed.configuredSecrets)
        assertEquals(all, installed.requested)
        assertEquals(PluginAccess(setOf("url")), installed.approved)
        assertEquals(PluginAccess(secrets = setOf("token")), installed.pending)
        assertEquals(listOf(AvailablePlugin(PluginDefinition("test.notify", "Notify"), Notifying().manifest.settings, all)), installations.list().available)
    }

    test("approval is within what the plugin requests, and effective access also within host policy") {
        val (installations, _) = installations(policy = { _, requested -> requested intersect PluginAccess(secrets = setOf("token")) })
        attempt { installations.install(InstallPluginParams(home, secretUpdates = mapOf("token" to SecretUpdate.Replace("t")))) }.getOrNull()!!
        assertEquals(Either.Left(PluginError.Invalid("Approve only access Notify requests")),
            attempt { installations.approve(ApprovePluginParams(home, PluginAccess(setOf("url", "other")))) })
        val approved = attempt { installations.approve(ApprovePluginParams(home, all)) }.getOrNull()!!
        assertEquals(all, approved.approved)
        assertEquals(PluginAccess(secrets = setOf("token")), approved.effective)
        assertEquals(PluginAccess(), approved.pending)
    }

    test("instances keep their own settings and approvals") {
        val (installations, _) = installations()
        attempt {
            installations.install(InstallPluginParams(home, secretUpdates = mapOf("token" to SecretUpdate.Replace("a")), approved = all))
            installations.install(InstallPluginParams(work, mapOf("url" to "https://work.example"), mapOf("token" to SecretUpdate.Replace("b")), PluginAccess(secrets = setOf("token"))))
            installations.configure(ConfigurePluginParams(work, mapOf("url" to "https://office.example"), mapOf("token" to SecretUpdate.Keep)))
        }.getOrNull()!!
        assertEquals(mapOf("token" to "a"), installations.installed(home)!!.options)
        assertEquals(InstallationConfig(work, mapOf("url" to "https://office.example", "token" to "b"), PluginAccess(secrets = setOf("token"))), installations.installed(work))
        assertEquals(listOf("notify", "notify/work"), installations.services(ServiceKind.Notifications).map { it.id })
        installations.uninstall(work)
        installations.uninstall(work)
        assertEquals(listOf(home), installations.list().installations.map { it.instance })
        assertEquals(listOf("notify"), installations.services(ServiceKind.Notifications).map { it.id })
    }

    test("typed errors for unknown plugins, missing and duplicate installations and invalid settings") {
        val (installations, _) = installations()
        assertEquals(Either.Left(PluginError.NoPlugin("nope")), attempt { installations.install(InstallPluginParams(PluginInstanceId("nope"))) })
        assertEquals(Either.Left(PluginError.NotInstalled(work)), attempt { installations.get(work) })
        assertEquals(Either.Left(PluginError.NotInstalled(work)), attempt { installations.approve(ApprovePluginParams(work, all)) })
        assertEquals(Either.Left(PluginError.Invalid("Token is required")), attempt { installations.install(InstallPluginParams(home)) })
        val install = InstallPluginParams(home, secretUpdates = mapOf("token" to SecretUpdate.Replace("t")))
        attempt { installations.install(install) }.getOrNull()!!
        assertEquals(Either.Left(PluginError.Installed(home)), attempt { installations.install(install) })
    }

    test("a service's first save installs and approves what it requests; later saves don't widen approval") {
        val (installations, _) = installations()
        installations.saveFromService(home, mapOf("token" to "t"))
        assertEquals(InstallationConfig(home, mapOf("token" to "t"), all), installations.installed(home))
        attempt { installations.approve(ApprovePluginParams(home, PluginAccess(setOf("url")))) }.getOrNull()!!
        installations.saveFromService(home, mapOf("token" to "u"))
        assertEquals(InstallationConfig(home, mapOf("token" to "u"), PluginAccess(setOf("url"))), installations.installed(home))
    }

    test("moves a format-2 provider's service options into an approved installation once") {
        val (installations, _) = installations()
        val config = ServerConfig(notifications = ServiceSettings("notify", mapOf("token" to "t", "url" to "https://self.example"), push = false))
        val migrated = installations.migrate(config)
        assertEquals(ServiceSettings("notify", push = false), migrated.notifications)
        assertEquals(PluginsConfig(listOf(InstallationConfig(home, mapOf("token" to "t", "url" to "https://self.example"), all)), migrated = true), migrated.plugins)
        assertSame(migrated, installations.migrate(migrated))
        val uninstalled = migrated.copy(notifications = config.notifications, plugins = migrated.plugins.copy(installations = emptyList()))
        assertSame(uninstalled, installations.migrate(uninstalled))
        val other = ServerConfig(search = ServiceSettings("builtin", mapOf("key" to "k")))
        assertEquals(other, installations.migrate(other))
    }
}
