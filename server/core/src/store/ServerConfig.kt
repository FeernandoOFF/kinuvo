package kinuvo.server.store

import kinuvo.server.plugin.readTextOrNull
import kinuvo.server.plugin.writeAtomically
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import kinuvo.server.knowledge.KnowledgeConfig
import kinuvo.server.tasks.TasksConfig
import kinuvo.server.voice.VoiceConfig
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.service.ServiceSettings
import kinuvo.protocol.approval.TrustRules
import kotlinx.serialization.Serializable
import kinuvo.server.plugin.ModelProviderConfig
import kinuvo.protocol.model.ProviderModelRef
import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginInstanceId

/** `config.yaml` in the home folder: everything set up for the whole Server. [rules] are its Trust and Deny rules, for every Agent. */
@Serializable
data class ServerConfig(
    val timezone: String? = null,
    val tracing: Boolean = true,
    val liveVoiceEnabled: Boolean = true,
    val imageModel: ProviderModelRef? = null,
    val knowledge: KnowledgeConfig = KnowledgeConfig(),
    val reflection: ReflectionConfig = ReflectionConfig(),
    val tasks: TasksConfig = TasksConfig(),
    val search: ServiceSettings = ServiceSettings(),
    val notifications: ServiceSettings = ServiceSettings(),
    val rules: TrustRules = TrustRules(),
    val providers: Map<String, ModelProviderConfig> = emptyMap(),
    val voice: VoiceConfig = VoiceConfig(),
    val plugins: PluginsConfig = PluginsConfig(),
) {
    fun service(kind: ServiceKind) = if (kind == ServiceKind.Search) search else notifications
    fun service(kind: ServiceKind, settings: ServiceSettings) = if (kind == ServiceKind.Search) copy(search = settings) else copy(notifications = settings)
}

/** Plugin installation instances; [migrated] records the one-time move of service options into installations. */
@Serializable
data class PluginsConfig(val installations: List<InstallationConfig> = emptyList(), val migrated: Boolean = false)

/** One installation instance: its settings [options] (values may hold `${'$'}{…}` references) and the access an admin [approved]. */
@Serializable
data class InstallationConfig(val instance: PluginInstanceId, val options: Map<String, String> = emptyMap(), val approved: PluginAccess = PluginAccess())

@Serializable
data class ReflectionConfig(val provider: String? = null, val model: String? = null)

private val yaml = Yaml(configuration = YamlConfiguration(encodeDefaults = false))
private val configLock = Lock()

/** `config.yaml`, or the defaults when it's missing. */
fun AgentFiles.config(): ServerConfig =
    serverConfig.readTextOrNull()?.takeIf { it.isNotBlank() }?.let { yaml.decodeFromString(ServerConfig.serializer(), it) } ?: ServerConfig()

/** Owner-only, since options can hold API keys. */
fun AgentFiles.updateConfig(transform: (ServerConfig) -> ServerConfig) = configLock.withLock {
    val old = config()
    val new = transform(old)
    if (new != old) writeAtomically(serverConfig, yaml.encodeToString(ServerConfig.serializer(), new), private = true)
}
