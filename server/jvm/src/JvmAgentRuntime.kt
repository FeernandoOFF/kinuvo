package kinuvo.server.jvm

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.protocol.device.currentArch
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.SecretProvider
import kinuvo.server.plugin.format2.Plugin
import kinuvo.harness.builtin.plugin.ModelSource
import kinuvo.server.plugin.*
import kinuvo.harness.builtin.AgentModel
import kinuvo.harness.builtin.NativeExecutionFactory
import kinuvo.server.*
import kinuvo.server.store.*
import kinuvo.protocol.model.ModelsCatalog
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kinuvo.protocol.device.currentPlatform
import kinuvo.server.providers.ModelProviders

class JvmAgentRuntime private constructor(home: Path, installed: Installed, modelFactory: ((AgentConfig) -> AgentModel)?) : AgentRuntime(
    installed.dependencies, { NativeExecutionFactory(it, installed.sources, modelFactory) },
    platformDescription = "${currentPlatform.displayName} ${currentArch.displayName}",
    unmanagedModels = modelFactory != null,
) {
    val files = AgentFiles(home)
    constructor(home: Path = kinuvoHome(), store: Store? = null, providers: ModelProviders<ModelSource>? = null,
        modelFactory: ((AgentConfig) -> AgentModel)? = null, sources: Sources = Sources.system(),
        plugins: List<ServerPlugin>? = null, secretProviders: List<SecretProvider>? = null,
        /** Overrides the model catalog; a scripted [modelFactory] defaults to an empty, network-free one unless given its own. */
        modelCatalog: (suspend (refresh: Boolean) -> ModelsCatalog)? = null,
        /** Format-2 plugins; the host's own unless [plugins] replaces its plugins. */
        inProcess: List<Plugin>? = null,
    ) : this(home, install(home, store, providers, plugins, inProcess ?: if (plugins == null) jvmInProcessPlugins() else emptyList(), secretProviders, sources,
        modelCatalog ?: if (modelFactory != null) ({ _: Boolean -> ModelsCatalog() }) else null), modelFactory)

    private class Installed(val dependencies: RuntimeDependencies, val sources: () -> List<ModelSource>)

    private companion object {
        private fun install(home: Path, store: Store?, providers: ModelProviders<ModelSource>?, plugins: List<ServerPlugin>?, inProcess: List<Plugin>, secretProviders: List<SecretProvider>?, systemSources: Sources,
            modelCatalog: (suspend (refresh: Boolean) -> ModelsCatalog)?): Installed = runBlocking {
            val files = AgentFiles(home)
            val secrets = Secrets(secretProviders ?: jvmSecretProviders(files))
            val owned = mutableListOf<ServerPlugin>()
            val (sources, selected) = try {
                if (plugins != null) (providers?.sources ?: { emptyList() }) to plugins
                else (providers ?: jvmProviders(files, systemSources, secrets, owned::add)).let { it.sources to jvmPlugins(files, systemSources, secrets, it, owned::add) }
            } catch (e: Throwable) {
                ServerResources(owned).close()
                throw e
            }
            ServerInstallation.assemble(files, store, selected, inProcess, modelSources = sources,
                secrets = secrets, userHome = Path(System.getProperty("user.home")), sources = systemSources, modelCatalog = modelCatalog).let { Installed(it, sources) }
        }
    }
}
