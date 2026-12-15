package kinuvo.protocol.plugin

import kinuvo.protocol.settings.SecretUpdate
import kinuvo.protocol.settings.SettingsSchema
import kotlinx.serialization.Serializable

/** A plugin this Server can install, with its settings schema and the access its manifest requests. */
@Serializable
data class AvailablePlugin(val plugin: PluginDefinition, val schema: SettingsSchema = SettingsSchema(), val requested: PluginAccess = PluginAccess())

/**
 * One installation instance of a plugin: its settings [schema] and [values] (sensitive ones masked), the access its manifest
 * [requested], what an admin [approved], and what the host lets it reach ([effective]: requested ∩ approved ∩ host policy).
 */
@Serializable
data class PluginInstallation(
    val instance: PluginInstanceId,
    val name: String,
    val schema: SettingsSchema = SettingsSchema(),
    val values: Map<String, String> = emptyMap(),
    val configuredSecrets: Set<String> = emptySet(),
    val requested: PluginAccess = PluginAccess(),
    val approved: PluginAccess = PluginAccess(),
    val effective: PluginAccess = PluginAccess(),
) {
    /** Requested access not yet approved, e.g. after the plugin starts declaring more. */
    val pending get() = requested without approved
}

/** This access without what [other] already allows. */
infix fun PluginAccess.without(other: PluginAccess) = PluginAccess(network - other.network, files.filterKeys { it !in other.files }, secrets - other.secrets)

@Serializable
data class PluginInstallations(val available: List<AvailablePlugin> = emptyList(), val installations: List<PluginInstallation> = emptyList())

/** Installs [instance] with [values] (sensitive ones through [secretUpdates]) and approves [approved] of what it requests. */
@Serializable
data class InstallPluginParams(
    val instance: PluginInstanceId,
    val values: Map<String, String> = emptyMap(),
    val secretUpdates: Map<String, SecretUpdate> = emptyMap(),
    val approved: PluginAccess = PluginAccess(),
)

/** Saves [instance]'s settings; a sensitive setting without an update is cleared. */
@Serializable
data class ConfigurePluginParams(
    val instance: PluginInstanceId,
    val values: Map<String, String> = emptyMap(),
    val secretUpdates: Map<String, SecretUpdate> = emptyMap(),
)

/** Replaces what an admin approved for [instance]; it must be within what the plugin requests. */
@Serializable
data class ApprovePluginParams(val instance: PluginInstanceId, val approved: PluginAccess)

@Serializable
data class PluginInstanceRef(val instance: PluginInstanceId)
