package kinuvo.server.plugin

import io.ktor.http.Url
import kinuvo.protocol.knowledge.KnowledgeSettings
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.settings.SecretUpdate
import kinuvo.protocol.settings.SettingsField
import kinuvo.protocol.settings.SettingsFieldType
import kinuvo.protocol.settings.SettingsSchema
import kinuvo.protocol.plugin.PluginAccess

interface ConfigurableProvider {
    val id: String
    val name: String get() = id
    val settings: SettingsSchema get() = SettingsSchema()
    val hostAccess: PluginAccess get() = PluginAccess()

    fun effectiveOptions(options: Map<String, String>): Map<String, String> =
        settings.fields.mapNotNull { field -> field.defaultValue?.let { field.key to it } }.toMap() + options.filterValues { it.isNotBlank() }

    /** What [options] (defaults applied) let it reach through its [PluginHost]: the settings [hostAccess] names. */
    fun grants(instance: PluginInstanceId, options: Map<String, String>): PluginGrants {
        val effective = effectiveOptions(options)
        return PluginGrants(instance, effective.filterKeys { it in hostAccess.network }, secrets = effective.filterKeys { it in hostAccess.secrets })
    }

    /** The sensitive settings [options] hold a value for. */
    fun configuredSecrets(options: Map<String, String>): Set<String> =
        settings.fields.filter { it.sensitive && !options[it.key].isNullOrBlank() }.map { it.key }.toSet()

    /**
     * [options] from a client with [updates] for its sensitive settings applied over [saved] ones (a sensitive setting
     * without an update is cleared), checked; e.g. to save settings or try them before they're saved.
     */
    fun merged(saved: Map<String, String>, options: Map<String, String>, updates: Map<String, SecretUpdate>): Map<String, String> {
        val fields = settings.fields.associateBy { it.key }
        require(updates.keys.all { fields[it]?.sensitive == true }) { "Secret updates must name a sensitive setting" }
        require(options.keys.none { fields[it]?.sensitive == true }) { "Use a secret update for sensitive settings" }
        val merged = options.mapValues { (_, value) -> value.trim() }.toMutableMap()
        updates.forEach { (key, update) ->
            when (update) {
                SecretUpdate.Keep -> saved[key]?.let { merged[key] = it }
                SecretUpdate.Remove -> merged.remove(key)
                is SecretUpdate.Replace -> {
                    require(update.value.isNotBlank() && update.value != KnowledgeSettings.SECRET) { "Give a replacement for ${fields.getValue(key).label}" }
                    merged[key] = update.value.trim()
                }
            }
        }
        val result = merged.filterValues { it.isNotEmpty() }
        if (updates.any { (key, update) -> update == SecretUpdate.Keep && !saved[key].isNullOrBlank() }) {
            val before = effectiveOptions(saved)
            val after = effectiveOptions(result)
            require(hostAccess.network.all { before[it] == after[it] }) { "Re-enter secrets when changing connection settings" }
        }
        return result.also(::checkOptions)
    }

    /** Validates without starting resources, resolving Secret references or making requests. */
    fun checkOptions(options: Map<String, String>) {
        require(settings.supported) { "Unsupported settings schema for $name" }
        val fields = settings.fields.associateBy { it.key }
        require(fields.size == settings.fields.size) { "Duplicate settings fields for $name" }
        require(options.keys.all { it in fields }) { "Unknown setting for $name" }
        val effective = effectiveOptions(options)
        for (field in settings.fields) {
            val value = effective[field.key].orEmpty()
            require(!field.required || value.isNotBlank()) { "${field.label} is required" }
            if (value.isBlank() || SecretReferences.hasReferences(value)) continue
            val valid = when (field.type) {
                SettingsFieldType.Text -> true
                SettingsFieldType.Boolean -> value == "true" || value == "false"
                SettingsFieldType.Integer -> value.toLongOrNull() != null
                SettingsFieldType.Choice -> value in field.choices
                SettingsFieldType.Url -> runCatching { httpServiceUrl(value) }.isSuccess
                else -> false
            }
            require(valid) { "Invalid ${field.label}" }
        }
    }
}

/** [options] as clients see them: sensitive (or unknown) values that aren't just a reference are masked as [KnowledgeSettings.SECRET]. */
fun maskedOptions(fields: List<SettingsField>, options: Map<String, String>): Map<String, String> {
    val known = fields.associateBy { it.key }
    return options.mapValues { (key, value) ->
        if (known[key]?.sensitive != false && value.isNotEmpty() && !SecretReferences.isReference(value)) KnowledgeSettings.SECRET else value
    }
}

/** Checked after interpolation, before a service sends any credentials. */
fun httpServiceUrl(value: String): String {
    val candidate = value.trim()
    val url = runCatching { Url(candidate) }.getOrNull()
    require(url != null && candidate.startsWith("${url.protocol.name}://", ignoreCase = true) &&
        url.protocol.name in listOf("http", "https") && url.host.isNotBlank()) { "Server URL must be an absolute HTTP or HTTPS URL" }
    return candidate.trimEnd('/')
}
