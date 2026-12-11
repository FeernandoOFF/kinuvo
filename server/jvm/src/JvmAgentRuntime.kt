package kinuvo.server.jvm

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.protocol.device.currentArch
import kinuvo.harness.AgentConfig
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.SecretProvider
import kinuvo.harness.builtin.plugin.ModelSource
import kinuvo.server.plugin.*
import kinuvo.harness.builtin.AgentModel
import kinuvo.harness.builtin.NativeExecutionFactory
import kinuvo.server.*
import kinuvo.server.store.*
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
        modelFactory: ((AgentConfig) -> AgentModel)? = null, clock: () -> Long = System::currentTimeMillis,
        plugins: List<ServerPlugin>? = null, secretProviders: List<SecretProvider>? = null,
    ) : this(home, install(home, store, providers, plugins, secretProviders, clock), modelFactory)

    private class Installed(val dependencies: RuntimeDependencies, val sources: () -> List<ModelSource>)

    private companion object {
        private fun install(home: Path, store: Store?, providers: ModelProviders<ModelSource>?, plugins: List<ServerPlugin>?, secretProviders: List<SecretProvider>?, clock: () -> Long): Installed = runBlocking {
            val systemSources = Sources.system()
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
            ServerInstallation.assemble(files, store, selected, modelSources = sources,
                secrets = secrets, userHome = Path(System.getProperty("user.home")), sources = systemSources, clock = clock).let { Installed(it, sources) }
        }
    }
}
