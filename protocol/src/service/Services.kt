package kinuvo.protocol.service

import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.without
import kinuvo.protocol.settings.SecretUpdate
import kinuvo.protocol.settings.SettingsProvider
import kotlinx.serialization.Serializable

/** Server-wide services set up in Settings: web search and notifications, in `config.yaml`. */
@Serializable
enum class ServiceKind { Search, Notifications }

/**
 * The [provider] in use (null: none) and its [options], whose values may hold `${…}` references. Secret options come
 * back masked; changes use [SecretUpdate]. For Notifications, [push] also pushes them to paired Devices, with or without a provider.
 */
@Serializable
data class ServiceSettings(val provider: String? = null, val options: Map<String, String> = emptyMap(), val push: Boolean = true)

/** The settings and the providers this Server has. */
@Serializable
data class ServiceSetup(
    val kind: ServiceKind,
    val settings: ServiceSettings,
    val providers: List<SettingsProvider> = emptyList(),
    val configuredSecrets: Set<String> = emptySet(),
    /** What each plugin provider, by ID, requests and has been approved to reach; allow it with `plugin.approve`. */
    val access: Map<String, ServiceAccess> = emptyMap(),
    val configurations: Map<String, ServiceConfiguration> = emptyMap(),
)

/** Each selectable provider's saved installation settings, with secrets masked. */
@Serializable
data class ServiceConfiguration(val options: Map<String, String> = emptyMap(), val configuredSecrets: Set<String> = emptySet())

/** What the installation behind a provider requests and what an admin approved. */
@Serializable
data class ServiceAccess(val instance: PluginInstanceId, val requested: PluginAccess = PluginAccess(), val approved: PluginAccess = PluginAccess()) {
    val pending get() = requested without approved
}

@Serializable
data class ServiceRef(val kind: ServiceKind)

@Serializable
data class SaveServiceParams(val kind: ServiceKind, val settings: ServiceSettings, val secretUpdates: Map<String, SecretUpdate> = emptyMap())

/** Tries [settings] (the saved ones when null): a search for [input], or a notification saying it. */
@Serializable
data class TestServiceParams(
    val kind: ServiceKind,
    val settings: ServiceSettings? = null,
    val input: String? = null,
    val secretUpdates: Map<String, SecretUpdate> = emptyMap(),
)

@Serializable
data class ServiceTestResult(val summary: String? = null, val error: String? = null)
