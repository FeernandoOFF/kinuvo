package kinuvo.server.plugins

import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kinuvo.protocol.plugin.*
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.settings.SecretUpdate
import kinuvo.server.plugin.ConfigurableProvider
import kinuvo.server.plugin.format2.Plugin
import kinuvo.server.plugin.format2.contains
import kinuvo.server.plugin.maskedOptions
import kinuvo.server.store.InstallationConfig
import kinuvo.server.store.PluginsConfig
import kinuvo.server.store.ServerConfig

/** Where installations persist; [update] is one read-modify-write. */
interface InstallationStore {
    fun read(): PluginsConfig
    fun update(transform: (PluginsConfig) -> PluginsConfig)

    class Memory(private var config: PluginsConfig = PluginsConfig()) : InstallationStore {
        private val lock = Lock()
        override fun read() = lock.withLock { config }
        override fun update(transform: (PluginsConfig) -> PluginsConfig) = lock.withLock { config = transform(config) }
    }
}

/**
 * Installation instances of the in-process plugins (ADR 0054). Each binds its own settings and approved access; what it
 * reaches is the intersection of what its manifest requests, what an admin approved and the [tier]'s host policy.
 */
class Installations(private val tier: InProcessPlugins, private val store: InstallationStore) {
    fun installed(instance: PluginInstanceId): InstallationConfig? = store.read().installations.firstOrNull { it.instance == instance }

    /** What an admin approved for [instance]; nothing when it isn't installed. */
    fun approved(instance: PluginInstanceId) = installed(instance)?.approved ?: PluginAccess()

    fun list() = PluginInstallations(
        tier.plugins.map { AvailablePlugin(it.manifest.plugin, it.manifest.settings, it.manifest.access) },
        store.read().installations.mapNotNull { config -> tier.plugin(config.instance.pluginId)?.let { view(it, config) } },
    )

    context(_: Raise<PluginError>)
    fun get(instance: PluginInstanceId): PluginInstallation = view(plugin(instance.pluginId), installed(instance) ?: raise(PluginError.NotInstalled(instance)))

    context(_: Raise<PluginError>)
    fun install(p: InstallPluginParams): PluginInstallation {
        val plugin = plugin(p.instance.pluginId)
        val options = merged(plugin, emptyMap(), p.values, p.secretUpdates)
        checkApproval(plugin, p.approved)
        var exists = false
        store.update { config ->
            exists = config.installations.any { it.instance == p.instance }
            if (exists) config else config.copy(installations = config.installations + InstallationConfig(p.instance, options, p.approved))
        }
        ensure(!exists) { PluginError.Installed(p.instance) }
        return get(p.instance)
    }

    context(_: Raise<PluginError>)
    fun configure(p: ConfigurePluginParams): PluginInstallation {
        val plugin = plugin(p.instance.pluginId)
        val saved = installed(p.instance) ?: raise(PluginError.NotInstalled(p.instance))
        val options = merged(plugin, saved.options, p.values, p.secretUpdates)
        change(p.instance) { it.copy(options = options) }
        return get(p.instance)
    }

    context(_: Raise<PluginError>)
    fun approve(p: ApprovePluginParams): PluginInstallation {
        checkApproval(plugin(p.instance.pluginId), p.approved)
        change(p.instance) { it.copy(approved = p.approved) }
        return get(p.instance)
    }

    fun uninstall(instance: PluginInstanceId) = store.update { config -> config.copy(installations = config.installations.filterNot { it.instance == instance }) }

    /**
     * Saves [options] for [instance] from a service's settings. A first save installs it, approving what its manifest
     * requests: the settings form shows each field that binds that access. A later save never widens an approval.
     */
    fun saveFromService(instance: PluginInstanceId, options: Map<String, String>) = store.update { config ->
        val plugin = requireNotNull(tier.plugin(instance.pluginId)) { "No plugin ${instance.pluginId}" }
        val existing = config.installations.firstOrNull { it.instance == instance }
        config.copy(installations = if (existing == null) config.installations + InstallationConfig(instance, options, plugin.manifest.access)
            else config.installations.map { if (it.instance == instance) it.copy(options = options) else it })
    }

    /** Each [kind] service: the default instance of every plugin, installed or not, and every other installed instance. */
    fun services(kind: ServiceKind): List<ServiceContribution> {
        val installed = store.read().installations.map { it.instance }
        return tier.services(kind) { plugin -> (listOf(plugin.instance) + installed.filter { it.pluginId == plugin.instance.pluginId }).distinct() }
    }

    /**
     * Moves [config]'s service options for a format-2 provider into its default installation, once. Those options were
     * the provider's grants, and any declared resource was reachable as soon as its field was set, so the installation
     * is approved for what its manifest requests.
     */
    fun migrate(config: ServerConfig): ServerConfig {
        if (config.plugins.migrated) return config
        var migrated = config
        ServiceKind.entries.forEach { kind ->
            val settings = migrated.service(kind)
            val service = tier.services(kind).firstOrNull { it.id == settings.provider } ?: return@forEach
            if (settings.options.isEmpty()) return@forEach
            val plugins = migrated.plugins
            val installations = if (plugins.installations.any { it.instance == service.instance }) plugins.installations
                else plugins.installations + InstallationConfig(service.instance, settings.options, service.plugin.manifest.access)
            migrated = migrated.service(kind, settings.copy(options = emptyMap())).copy(plugins = plugins.copy(installations = installations, migrated = true))
        }
        return migrated
    }

    context(_: Raise<PluginError>)
    private fun plugin(pluginId: String) = tier.plugin(pluginId) ?: raise(PluginError.NoPlugin(pluginId))

    context(_: Raise<PluginError>)
    private fun change(instance: PluginInstanceId, transform: (InstallationConfig) -> InstallationConfig) {
        var found = false
        store.update { config ->
            config.copy(installations = config.installations.map { if (it.instance == instance) transform(it).also { found = true } else it })
        }
        ensure(found) { PluginError.NotInstalled(instance) }
    }

    context(_: Raise<PluginError>)
    private fun checkApproval(plugin: Plugin, approved: PluginAccess) =
        ensure(approved in plugin.manifest.access) { PluginError.Invalid("Approve only access ${plugin.manifest.plugin.name} requests") }

    context(_: Raise<PluginError>)
    private fun merged(plugin: Plugin, saved: Map<String, String>, values: Map<String, String>, updates: Map<String, SecretUpdate>) =
        // A provider's merged is a plugin edge that rejects options with require.
        try { settings(plugin).merged(saved, values, updates) } catch (e: IllegalArgumentException) { raise(PluginError.Invalid(e.message ?: "Invalid settings")) }

    private fun view(plugin: Plugin, config: InstallationConfig): PluginInstallation {
        val settings = settings(plugin)
        return PluginInstallation(
            config.instance, plugin.manifest.plugin.name, plugin.manifest.settings,
            maskedOptions(plugin.manifest.settings.fields, config.options), settings.configuredSecrets(config.options),
            plugin.manifest.access, config.approved, tier.allowed(plugin, config.instance, config.approved),
        )
    }

    private fun settings(plugin: Plugin) = object : ConfigurableProvider {
        override val id = plugin.manifest.plugin.id
        override val name = plugin.manifest.plugin.name
        override val settings = plugin.manifest.settings
        override val hostAccess = plugin.manifest.access
    }
}
