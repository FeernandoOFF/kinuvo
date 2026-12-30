package kinuvo.harness.claudecode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val POLICY_SOURCE = "policySettings"

private val AllowedKeys = setOf("cleanupPeriodDays", "forceLoginOrgUUID", "requiredMinimumVersion", "model", "permissions")
private val AllowedPermissionKeys = setOf("deny", "ask", "disableBypassPermissionsMode")

/**
 * Why the settings the CLI serves cannot be trusted, or null. Managed `policySettings` survive an empty `--setting-sources`, so they are checked rather than assumed absent.
 * Only a reviewed allowlist of keys that cannot weaken the Policy gate or run code is accepted, in `effective` and in the one permitted source:
 * `cleanupPeriodDays`, `forceLoginOrgUUID`, `requiredMinimumVersion`, `model`, and `permissions` limited to `deny`, `ask` and `disableBypassPermissionsMode: "disable"`.
 * Anything else (hooks, enabledPlugins, env, apiKeyHelper, `permissions.allow`, a default mode, ...) is refused, as is any state but `ok`, which an inaccessible policy does not report.
 * A personal plan has no organization to manage it and reports `ineligible`, which is accepted only while no source serves anything.
 */
internal fun settingsRefusal(response: SettingsResponse): String? {
    val personal = response.servedSettingsState == "ineligible" && response.sources.isEmpty()
    if (response.servedSettingsState != "ok" && !personal) return "Claude Code settings are not fully served (${response.servedSettingsState.take(40)})"
    response.sources.firstOrNull { it.source != POLICY_SOURCE }?.let { return "Settings come from an unexpected source" }
    val layers = listOf(response.effective) + response.sources.map { it.settings }
    for (settings in layers) {
        val key = settings.keys.firstOrNull { it !in AllowedKeys }
        if (key != null) return "Claude Code settings change '${key.take(40)}', which is not allowed"
        if (!settings.valid()) return "Claude Code settings have an unexpected value"
    }
    return null
}

private fun JsonObject.valid(): Boolean = all { (key, value) ->
    when (key) {
        "cleanupPeriodDays", "requiredMinimumVersion", "model" -> value is JsonPrimitive
        "forceLoginOrgUUID" -> value is JsonPrimitive || (value is JsonArray && value.all { it is JsonPrimitive })
        else -> value.validPermissions()
    }
}

private fun JsonElement.validPermissions(): Boolean {
    val permissions = this as? JsonObject ?: return false
    return permissions.all { (key, value) ->
        when (key) {
            "disableBypassPermissionsMode" -> value == JsonPrimitive("disable")
            in AllowedPermissionKeys -> value is JsonArray && value.all { it is JsonPrimitive && it.isString }
            else -> false
        }
    }
}
