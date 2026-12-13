package kinuvo.server

import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.PluginHosts
import kinuvo.server.plugin.checkPluginInstances
import kinuvo.server.plugin.format2.Plugin
import kinuvo.server.plugin.format2.PluginPolicy
import kinuvo.server.plugins.InProcessPlugins
import kinuvo.server.plugin.readTextOrNull
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.plugin.*
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsChannel
import io.ktor.utils.io.readBuffer
import kinuvo.harness.ModelPolicy
import kinuvo.protocol.model.ModelsCatalog
import kinuvo.server.artifacts.Artifacts
import kinuvo.server.devices.DevicesArchive
import kinuvo.server.devices.DevicesImport
import kinuvo.server.execution.ExecutionArchive
import kinuvo.server.execution.ExecutionImport
import kinuvo.server.execution.InboxArchive
import kinuvo.server.execution.InboxImport
import kinuvo.server.routines.Routines
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.store.*
import kinuvo.server.tools.WebFetchTool
import kinuvo.server.voice.OpenAICompatibleVoice
import kinuvo.protocol.session.*
import kinuvo.sources.Sources
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kinuvo.server.providers.ModelProvider
import kinuvo.server.providers.checkModelSources
import kinuvo.server.providers.pairModelProviders

/** Both hosts install the same disk adapters and own the resulting resources through the runtime. */
object ServerInstallation {
    suspend fun assemble(
        files: AgentFiles,
        store: Store? = null,
        plugins: List<ServerPlugin> = emptyList(),
        /** Format-2 plugins, run in process. */
        inProcess: List<Plugin> = emptyList(),
        /** What this host lets any plugin installation reach, whatever is approved. */
        policy: PluginPolicy = PluginPolicy.Unrestricted,
        modelProviders: List<ModelProvider> = emptyList(),
        modelSources: () -> List<ModelPolicy> = { emptyList() },
        secrets: Secrets = Secrets(),
        userHome: Path = files.home,
        sources: Sources,
        /** Opens the database file in the Server home; the runtime owns and closes it. */
        database: suspend (Path) -> KinuvoDatabase = { KinuvoDatabase.open(it.toString(), sources.dispatchers.io) },
        /** Overrides the real, network-backed model catalog; a Server host leaves this null. */
        modelCatalog: (suspend (refresh: Boolean) -> ModelsCatalog)? = null,
    ): RuntimeDependencies {
        val clock = { sources.clock.now().toEpochMilliseconds() }
        var opened: KinuvoDatabase? = null
        var http: HttpClient? = null
        var hosts: PluginHosts? = null
        var voice: OpenAICompatibleVoice? = null
        val tier = try { InProcessPlugins(inProcess, policy) } catch (e: Throwable) {
            ServerResources(plugins).close()
            throw e
        }
        val resources = ServerResources(plugins, tier) { try { voice?.close() } finally { try { hosts?.close() } finally { try { http?.close() } finally { opened?.close() } } } }
        try {
            plugins.checkPluginInstances()
            require(plugins.none { it.instance in tier.instances }) { "Duplicate plugin instances" }
            checkModelSources(modelSources())
            SystemFileSystem.createDirectories(files.home)
            val kinuvoDatabase = database(Path(files.home, KinuvoDatabase.FILE_NAME)).also { opened = it }
            val inboxArchive = InboxArchive(files.home)
            val executionArchive = ExecutionArchive(files.home)
            InboxImport(files, kinuvoDatabase, inboxArchive, sources).run()
            ExecutionImport(files, kinuvoDatabase, executionArchive, sources).run()
            DevicesImport(Path(files.home, DevicesImport.FILE), kinuvoDatabase, DevicesArchive(files.home), sources).run()
            val installedStore = store ?: run {
                val archive = SessionArchive(files.home)
                SessionImport(files, kinuvoDatabase, archive, sources).run()
                FileStore(files, RoomSessions(kinuvoDatabase, sources, listOf(archive::delete, inboxArchive::delete, executionArchive::delete)))
            }
            val docs = FileAgentDocs(files)
            val providers = object : AbstractList<ModelProvider>() {
                private fun current() = (modelProviders + pairModelProviders(plugins, modelSources())).distinctBy { it.id }
                override val size get() = current().size
                override fun get(index: Int) = current()[index]
            }
            if (store == null) claimShadowedProviders(files, installedStore, providers)
            val client = HttpClient {
                followRedirects = true
                install(HttpTimeout) { requestTimeoutMillis = 30_000 }
            }.also { http = it }
            val pluginHosts = PluginHosts(client) { instance, value ->
                secrets.expand(value, files.loadEnv(), "Kinuvo: plugin ${instance.pluginId}/${instance.instanceId}")
            }.also { hosts = it }
            val voiceProviders = OpenAICompatibleVoice(client) { value ->
                secrets.expand(value, files.loadEnv(), "Kinuvo: voice provider")
            }.also { voice = it }.providers(files.config().voice).let { VoiceProviders(it.transcriber, it.processor, it.synthesizer, plugins.firstNotNullOfOrNull { plugin -> plugin.liveCalls }) }
            val settings = FileServerSettings(files, userHome, installedStore, plugins, secrets, pluginHosts, tier, sources)
            tier.activate()
            val catalog = ModelCatalog(Path(files.home, "cache", "models.json"), providers, {
                val response = client.get("https://models.dev/api.json")
                check(response.status.value == 200) { "Models.dev request failed" }
                val bytes = response.bodyAsChannel().readBuffer(10 * 1024 * 1024L + 1).readByteArray()
                require(bytes.size <= 10 * 1024 * 1024) { "Model catalog is too large" }
                Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            }, clock, sources.dispatchers.io)
            val attachmentFiles = FileAttachments(Path(files.home, "attachments"))
            val progress = object : ReflectionProgress {
                private val serializer = MapSerializer(SessionId.serializer(), Int.serializer())
                override fun get() = files.reflections.readTextOrNull()?.let { runCatching { Json.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()
                override fun save(progress: Map<SessionId, Int>) = writeAtomically(files.reflections, Json.encodeToString(serializer, progress))
            }
            val serverId = Path(files.home, "server-id").let { file ->
                file.readTextOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: sources.ids.next().also { writeAtomically(file, it) }
            }
            return RuntimeDependencies(installedStore, docs, FileSkillRepository(files, userHome), FileTrustRules(files),
                Routines(FileRoutineRepository(files), docs, defaultZone = { settings.timeZone }, clock = clock, random = sources.random),
                Artifacts(FileArtifacts(files.artifacts), sources.random, clock), settings.knowledge, settings.tasks,
                object : Attachments {
                    override fun upload(params: UploadAttachmentParams) = attachmentFiles.upload(params)
                    override fun get(id: String) = attachmentFiles.get(id)
                    override fun download(id: String) = attachmentFiles.download(id)
                    override fun bytes(attachment: Attachment) = attachmentFiles.bytes(attachment)
                }, settings, secrets, progress, serverId, resources, providers, modelCatalog ?: { catalog.list(it) }, { WebFetchTool(client, reader = it) }, files.traces.takeIf { files.config().tracing }, voiceProviders, sources, kinuvoDatabase)
        } catch (e: Throwable) {
            try { resources.close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
            throw e
        }
    }
}
