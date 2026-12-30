package kinuvo.harness.codex

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

internal const val HOOK_TIMEOUT_SECONDS = 600
/** How long an Approval waits: just under the hook's own limit, so the call is refused with a reason instead of Codex giving up on the hook. */
internal const val APPROVAL_WAIT_MILLIS = (HOOK_TIMEOUT_SECONDS - 10) * 1000L
internal const val KINUVO_MCP = "kinuvo"
internal const val KINUVO_PREFIX = "mcp__kinuvo__"
internal const val MCP_CAPABILITY_VAR = "KINUVO_MCP_CAPABILITY"
internal const val MCP_PATH = "/mcp"

/** The Kinuvo MCP server as Codex is configured to reach it: its [url] is the turn's credential proxy and [tools] the exact `enabled_tools` allowlist. */
internal data class CodexMcpConfig(val url: String, val tools: Set<String>)

private val ShellEnvironmentPolicy = JsonObject(mapOf("exclude" to JsonArray(listOf(JsonPrimitive(MCP_CAPABILITY_VAR)))))

/**
 * Every feature the adapter turns off, by the names `codex-cli` 0.178 to 0.180 accept: images, plan and user-input tools, sub-agents, PTY and unified
 * exec, Apps and connectors, plugins, browser and computer use, JS and Code Mode, goals and the tool-discovery routes.
 */
internal val DisabledFeatures = listOf(
    "view_image", "image_generation", "imagegenext",
    "request_permissions", "request_permissions_tool",
    "multi_agent", "multi_agent_v2", "collab", "enable_fanout", "agent_message_board", "agent_message_board_mcp",
    "incremental_exec_tools", "unified_exec", "unified_exec_tty", "experimental_use_unified_exec_tool", "unified_exec_zsh_fork", "shell_zsh_fork",
    "apps", "connectors", "enable_mcp_apps", "apps_early_resource_discovery",
    "plugins", "plugin_hooks", "remote_plugin", "plugin_sharing",
    "browser_use", "browser_use_external", "computer_use", "in_app_browser",
    "js_repl", "js_repl_tools_only", "code_mode", "code_mode_only",
    "goals", "sleep_tool", "tool_search", "search_tool", "memories", "memory_tool", "config_tools",
)

private const val CODE_MODE = "code_mode"
private val SearchFeatures = listOf("web_search_request", "web_search_cached", "standalone_web_search")

/**
 * The private home's generated `config.toml` for one turn. [hookCommand] is the trusted helper; [trusted] the hook key and hash Codex reported for it;
 * [projects] the workspace directories whose own config Codex should load, which the preflight then checks like every other layer.
 */
internal data class CodexProfile(
    val hookCommand: String,
    val webSearch: Boolean,
    val trusted: Pair<String, String>? = null,
    val projects: List<String> = emptyList(),
    val mcp: CodexMcpConfig? = null,
) {
    val webSearchMode get() = if (webSearch) "live" else "disabled"

    fun toToml(): String = buildString {
        appendLine("""cli_auth_credentials_store = "file"""")
        appendLine("""web_search = "$webSearchMode"""")
        appendLine("allow_login_shell = false")
        appendLine("[analytics]\nenabled = false")
        appendLine("[feedback]\nenabled = false")
        appendLine("[agents]\nenabled = false")
        appendLine("[shell_environment_policy]\nexclude = ${ShellEnvironmentPolicy["exclude"]}")
        mcp?.let {
            appendLine("[mcp_servers.$KINUVO_MCP]")
            appendLine("url = ${JsonPrimitive(it.url)}")
            appendLine("bearer_token_env_var = ${JsonPrimitive(MCP_CAPABILITY_VAR)}")
            appendLine("required = true")
            appendLine("default_tools_approval_mode = \"approve\"")
            appendLine("enabled_tools = ${JsonArray(it.tools.sorted().map(::JsonPrimitive))}")
        }
        appendLine("[tools.update_plan]\nenabled = false")
        appendLine("[tools.experimental_request_user_input]\nenabled = false")
        projects.forEach { appendLine("[projects.${JsonPrimitive(it)}]\ntrust_level = \"trusted\"") }
        appendLine("[features]\nhooks = true")
        (DisabledFeatures - CODE_MODE).forEach { appendLine("$it = false") }
        if (!webSearch) SearchFeatures.forEach { appendLine("$it = false") }
        // Some models only have Code Mode, which wakes the model (a billed request) this often while a command or its Approval is pending.
        appendLine("[features.$CODE_MODE]\nenabled = false\ndefault_exec_yield_time_ms = ${HOOK_TIMEOUT_SECONDS * 1000}")
        appendLine("[[hooks.PreToolUse]]\nmatcher = \"*\"")
        appendLine("[[hooks.PreToolUse.hooks]]")
        appendLine("type = \"command\"")
        appendLine("command = ${JsonPrimitive(hookCommand)}")
        appendLine("timeout = $HOOK_TIMEOUT_SECONDS")
        appendLine("onFailure = \"block\"")
        trusted?.let { (key, hash) ->
            appendLine("[hooks.state.${JsonPrimitive(key)}]")
            appendLine("trusted_hash = ${JsonPrimitive(hash)}")
        }
    }
}

/**
 * What a preflight expects of this turn's Codex. [allowedMcp] names the generated config's MCP servers; [workspaceMcp] the servers the user and project
 * layers define, each with the tools Codex lists for it.
 */
internal data class CodexExpectation(
    val profile: CodexProfile,
    val configPath: String,
    val allowedMcp: Set<String> = emptySet(),
    val canonical: (String) -> String = { it },
    val workspaceMcp: Map<String, Set<String>> = emptyMap(),
)

internal sealed interface HookCheck {
    data object Trusted : HookCheck
    data class NeedsTrust(val key: String, val hash: String) : HookCheck
}

private val HookEvents = setOf("preToolUse", "permissionRequest")

/**
 * Why this turn's Codex must be refused, or null. Only what would let a tool run outside the Policy, or loosen it, counts: other hooks,
 * a disabled or modified Kinuvo hook, extra MCP servers, plugins, Apps, a re-enabled disabled tool, and notify, API or auth helpers.
 * Instructions, the model and other keys are left alone. The settings are read from the layers Codex merged (user, project, managed), never from the
 * effective config, which Codex fills with defaults; only the effective web search mode is compared.
 */
internal fun settingsRefusal(config: ConfigReadResponse, requirements: ConfigRequirementsResponse, expectation: CodexExpectation): String? {
    val reported = config.layers ?: return "Codex did not report its settings layers"
    for (entry in reported) {
        val reportedLayer = entry as? JsonObject ?: return "Codex reported a settings layer that cannot be read"
        if (reportedLayer["disabledReason"].let { it is JsonPrimitive && it.isString }) continue
        val layer = reportedLayer["config"] as? JsonObject ?: return "Codex reported a settings layer that cannot be read"
        val source = reportedLayer["name"] as? JsonObject
        val generated = isGenerated(source, expectation)
        val workspace = !generated && source?.text("type") in WorkspaceLayers
        layerRefusal(layer, expectation, generated, workspace)?.let { return it }
    }
    val effective = config.config
    (effective["mcp_servers"] as? JsonObject)?.entries?.firstOrNull { (name, server) -> name != KINUVO_MCP && (server as? JsonObject)?.forwardsCapability() == true }
        ?.let { return "Codex settings forward Kinuvo's MCP credential to the MCP server '${it.key.take(40)}'" }
    if (expectation.profile.webSearch.not() && effective.text("web_search").let { it != null && it != "disabled" }) return "Codex enables web search where Kinuvo's Policy does not allow it"
    requirements.requirements?.let { required ->
        if ((required["allowManagedHooksOnly"] as? JsonPrimitive)?.booleanOrNull == true) return "Codex settings disable Kinuvo's hook"
        (required["featureRequirements"] as? JsonObject)?.forEach { (name, value) ->
            if (name in DisabledFeatures && (value as? JsonPrimitive)?.booleanOrNull == true) return "Codex settings enable the disabled feature '${name.take(40)}'"
        }
    }
    return null
}

private val WorkspaceLayers = setOf("user", "project")

private fun isGenerated(source: JsonObject?, expectation: CodexExpectation) =
    source?.text("type") == "user" && source.text("file")?.let { expectation.canonical(it) == expectation.canonical(expectation.configPath) } == true

/** The MCP servers the user and project layers define, which the owner allows with a warning; only valid once [settingsRefusal] passed. */
internal fun workspaceMcpServers(config: ConfigReadResponse, expectation: CodexExpectation): Set<String> =
    config.layers.orEmpty().mapNotNull { it as? JsonObject }
        .filter { layer -> layer["disabledReason"].let { !(it is JsonPrimitive && it.isString) } && !isGenerated(layer["name"] as? JsonObject, expectation) }
        .flatMap { ((it["config"] as? JsonObject)?.get("mcp_servers") as? JsonObject)?.keys.orEmpty() }
        .toSet()

/** A workspace stdio MCP server's own process, as Codex starts it at `thread/start`; [env] holds `NAME=value` for the variables the config sets and `NAME` for those it passes through. */
internal data class McpLaunch(val server: String, val command: String, val args: List<String>, val cwd: String?, val env: List<String>)

/** The stdio MCP servers the user and project layers (and the effective config) define and enable, which Codex would start; only valid once [settingsRefusal] passed. */
internal fun workspaceMcpLaunches(config: ConfigReadResponse, expectation: CodexExpectation): List<McpLaunch> {
    val layers = config.layers.orEmpty().mapNotNull { it as? JsonObject }
        .filter { layer -> layer["disabledReason"].let { !(it is JsonPrimitive && it.isString) } && !isGenerated(layer["name"] as? JsonObject, expectation) }
        .mapNotNull { (it["config"] as? JsonObject)?.get("mcp_servers") as? JsonObject }
    return (layers + listOfNotNull(config.config["mcp_servers"] as? JsonObject))
        .flatMap { servers -> servers.entries.filter { it.key != KINUVO_MCP }.mapNotNull { (name, server) -> (server as? JsonObject)?.let { launch(name, it) } } }
        .distinct().sortedBy { it.server }
}

private fun launch(server: String, config: JsonObject): McpLaunch? {
    if ((config["enabled"] as? JsonPrimitive)?.booleanOrNull == false) return null
    val command = config.text("command") ?: return null
    val args = (config["args"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    val env = (config["env"] as? JsonObject).orEmpty().map { (name, value) -> "$name=${(value as? JsonPrimitive)?.contentOrNull ?: value}" } +
        (config["env_vars"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    return McpLaunch(server, command, args, config.text("cwd"), env.toList())
}

private val CapabilityKeys = listOf("env", "env_vars", "bearer_token_env_var", "env_http_headers")

/** Whether the server's config would hand the turn's MCP capability to a process or request Kinuvo does not gate. */
private fun JsonObject.forwardsCapability() = CapabilityKeys.any { this[it]?.toString()?.contains(MCP_CAPABILITY_VAR) == true }

private val ProviderKeys = listOf("auth", "command", "base_url", "http_headers", "env_http_headers", "query_params", "env_key", "env_key_instructions")

/** The generated config names only its own MCP servers; user and project layers may add others, but never one whose hook names could pass for Kinuvo's. */
private fun layerRefusal(layer: JsonObject, expectation: CodexExpectation, generated: Boolean, workspace: Boolean): String? {
    (layer["mcp_servers"] as? JsonObject)?.keys?.firstOrNull { name ->
        when {
            generated -> name !in expectation.allowedMcp
            "${callableName(name)}__".startsWith("${KINUVO_MCP}__") -> true
            else -> !workspace
        }
    }?.let { return "Codex settings add the MCP server '${it.take(40)}'" }
    if (!generated) (layer["mcp_servers"] as? JsonObject)?.entries?.firstOrNull { (it.value as? JsonObject)?.forwardsCapability() == true }
        ?.let { return "Codex settings forward Kinuvo's MCP credential to the MCP server '${it.key.take(40)}'" }
    if (layer["plugins"].hasKeys() || layer["marketplaces"].hasKeys()) return "Codex settings add plugins"
    if (layer["apps"].present()) return "Codex settings add Apps"
    if (layer["notify"].present()) return "Codex settings add a notify helper"
    if (layer["profile"].present() || layer["profiles"].present()) return "Codex settings select a profile"
    if (layer["shell_environment_policy"].let { it.present() && it != ShellEnvironmentPolicy }) return "Codex settings change the environment of commands"
    if (layer["otel"].present()) return "Codex settings add telemetry exporters"
    if (layer["web_search_indexed_default"].present()) return "Codex settings change web search"
    for ((key, value) in layer) if (key.endsWith("_base_url") && value.present()) return "Codex settings change the model endpoint"
    (layer["model_providers"] as? JsonObject)?.values?.forEach { provider ->
        val entry = provider as? JsonObject ?: return@forEach
        if (ProviderKeys.any { entry[it].present() }) return "Codex settings change a model provider's endpoint, headers or auth"
    }
    if (layer["experimental_use_unified_exec_tool"].isTrue()) return "Codex settings enable the disabled feature 'unified_exec'"
    (layer["features"] as? JsonObject)?.let { features ->
        if (features["web_search"].present() || features["web_search_indexed_default"].present()) return "Codex settings change web search"
    }
    (layer["features"] as? JsonObject)?.forEach { (name, value) ->
        if (name in DisabledFeatures && (value.isTrue() || (value as? JsonObject)?.get("enabled").isTrue())) return "Codex settings enable the disabled feature '${name.take(40)}'"
    }
    val tools = layer["tools"] as? JsonObject
    if ((tools?.get("update_plan") as? JsonObject)?.get("enabled").isTrue()) return "Codex settings enable the plan tool"
    if ((tools?.get("experimental_request_user_input") as? JsonObject)?.get("enabled").isTrue()) return "Codex settings enable the user input tool"
    if (((layer["agents"] as? JsonObject)?.get("enabled")).isTrue()) return "Codex settings enable sub-agents"
    return null
}

private fun JsonElement?.isTrue() = (this as? JsonPrimitive)?.booleanOrNull == true

private fun JsonElement?.hasKeys() = (this as? JsonObject)?.isNotEmpty() == true || present()

private fun JsonElement?.present(): Boolean = when (this) {
    null, JsonNull -> false
    is JsonObject -> values.any { it.present() }
    is JsonArray -> isNotEmpty()
    is JsonPrimitive -> contentOrNull?.isNotEmpty() == true
}

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/**
 * Why the hooks Codex lists cannot be trusted, or the state of Kinuvo's own. Exactly one enabled, synchronous, unmanaged command hook must be ours
 * (the generated command, config file and event); any other hook that would run on a tool call is refused, as is a modified or disabled one.
 */
internal fun hookCheck(response: HooksListResponse, cwd: String, expectation: CodexExpectation): Pair<HookCheck?, String?> {
    val entries = response.data.filter { it.cwd == cwd || expectation.canonical(it.cwd) == expectation.canonical(cwd) }
    if (entries.isEmpty()) return null to "Codex did not list the hooks"
    if (entries.any { it.errors.isNotEmpty() }) return null to "Codex could not read its hooks"
    val hooks = entries.flatMap { it.hooks }
    val ours = hooks.filter { it.command == expectation.profile.hookCommand }
    for (hook in hooks - ours.toSet()) {
        val runs = hook.enabled && hook.trustStatus != "untrusted" && hook.trustStatus != "modified"
        if (runs && (hook.eventName in HookEvents || !hook.isManaged)) return null to "Codex has another ${hook.eventName.take(40)} hook"
    }
    val hook = ours.singleOrNull() ?: return null to "Kinuvo's hook is missing from Codex"
    val valid = hook.eventName == "preToolUse" && hook.handlerType == "command" && !hook.isAsync && !hook.isManaged && hook.enabled &&
        hook.timeoutSec == HOOK_TIMEOUT_SECONDS && (hook.matcher == null || hook.matcher in setOf("", "*", ".*")) &&
        hook.sourcePath != null && expectation.canonical(hook.sourcePath) == expectation.canonical(expectation.configPath)
    if (!valid) return null to "Kinuvo's hook was changed or disabled"
    val hash = hook.currentHash ?: return null to "Codex did not report the hook's hash"
    return when (hook.trustStatus) {
        "trusted" -> if (expectation.profile.trusted?.let { it == hook.key to hash } == true) HookCheck.Trusted to null else null to "Kinuvo's hook is not the trusted one"
        "untrusted" -> if (expectation.profile.trusted == null) HookCheck.NeedsTrust(hook.key, hash) to null else null to "Kinuvo's hook is not trusted"
        else -> null to "Kinuvo's hook was changed or disabled"
    }
}

/**
 * Why [servers] are not what the turn allows: any server that no config layer defines. [exact] also requires Kinuvo's server, connected, at the proxy
 * URL, with exactly the allowed tools, when the turn has one.
 */
internal fun mcpRefusal(servers: List<McpServerStatus>, expectation: CodexExpectation, exact: Boolean = false): String? {
    val allowed = expectation.allowedMcp + (expectation.workspaceMcp.keys - KINUVO_MCP)
    servers.firstOrNull { it.name !in allowed }?.let { return "Codex has the MCP server '${it.name.take(40)}'" }
    if (!exact) return null
    val mcp = expectation.profile.mcp ?: return null
    val server = servers.singleOrNull { it.name == KINUVO_MCP } ?: return "Codex does not have exactly Kinuvo's MCP server"
    val ready = server.runtimeStatus == "connected" && server.toolsError == null && server.httpUrl == mcp.url && server.tools.keys == mcp.tools
    return if (ready) null else "Codex's Kinuvo MCP server is not as configured"
}

/** Whether managed or enterprise configuration could run code at startup, before any preflight can see it. */
internal fun managedStartupHooks(config: ConfigReadResponse, requirements: ConfigRequirementsResponse): Boolean {
    val hooks = requirements.requirements?.get("hooks") as? JsonObject
    if (hooks != null && hooks.any { (key, value) -> key != "managedDir" && key != "windowsManagedDir" && value.present() }) return true
    return config.layers.orEmpty().any { layer ->
        val source = ((layer as? JsonObject)?.get("name") as? JsonObject)?.text("type")
        val hooksConfig = ((layer as? JsonObject)?.get("config") as? JsonObject)?.get("hooks") as? JsonObject
        source in setOf("mdm", "system", "enterpriseManaged", "legacyManagedConfigTomlFromFile", "legacyManagedConfigTomlFromMdm") && hooksConfig?.keys?.any { it != "state" } == true
    }
}
