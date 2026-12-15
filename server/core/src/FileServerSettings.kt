package kinuvo.server

import kinuvo.protocol.knowledge.KnowledgeError
import kinuvo.protocol.board.TaskError
import arrow.core.getOrElse
import arrow.core.raise.context.raise
import arrow.core.raise.context.ensure
import arrow.core.raise.context.either
import arrow.core.raise.Raise
import kinuvo.server.plugin.ConfigurableProvider
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.NoPluginHost
import kinuvo.server.plugin.Notification
import kinuvo.server.plugin.Notifier
import kinuvo.server.plugin.PluginHost
import kinuvo.server.plugin.PluginHosts
import kinuvo.server.plugin.SecretReferences
import kinuvo.server.plugin.instance
import kinuvo.server.plugin.maskedOptions
import kinuvo.server.knowledge.Knowledge
import kinuvo.server.store.AgentFiles
import kinuvo.server.plugin.createDirectories
import kinuvo.server.store.saveKnowledgeConfig
import kinuvo.server.store.saveTasksConfig
import kinuvo.server.plugin.TaskProvider
import kinuvo.server.tasks.TasksConfig
import kinuvo.protocol.model.ProviderModelRef
import kinuvo.protocol.capability.Integration
import kinuvo.protocol.knowledge.KnowledgeSettings
import kinuvo.protocol.knowledge.KnowledgeSetup
import kinuvo.protocol.knowledge.KnowledgeTestResult
import kotlinx.coroutines.CancellationException
import kinuvo.protocol.board.TaskListInfo
import kinuvo.protocol.board.TaskProviderRef
import kinuvo.protocol.board.TasksSettings
import kinuvo.protocol.board.TasksSetup
import kinuvo.server.store.FileBoard
import kinuvo.server.store.LocalTaskApp
import kinuvo.server.store.tasksConfig
import kinuvo.server.tasks.Tasks
import kotlinx.datetime.todayIn
import kinuvo.sources.Sources
import kinuvo.server.store.FileKnowledgeChangeLog
import kinuvo.server.store.MarkdownKnowledgeSource
import kinuvo.server.store.knowledgeConfig
import kinuvo.server.store.knowledgeConventions
import kinuvo.server.store.knowledgeRoot
import kinuvo.server.store.Store
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.plugin.WebSearch
import kinuvo.protocol.service.ServiceAccess
import kinuvo.protocol.service.ServiceError
import kinuvo.protocol.service.ServiceKind
import kinuvo.protocol.service.ServiceSettings
import kinuvo.protocol.service.ServiceConfiguration
import kinuvo.protocol.service.ServiceSetup
import kinuvo.protocol.service.ServiceTestResult
import kinuvo.protocol.service.TestServiceParams
import kinuvo.protocol.settings.SecretUpdate
import kinuvo.protocol.settings.SettingsProvider
import kinuvo.server.store.serviceConfig
import kinuvo.server.store.InstallationConfig
import kinuvo.server.store.ServerConfig
import kinuvo.server.store.config
import kinuvo.server.store.updateConfig
import kotlinx.datetime.TimeZone
import kotlinx.io.files.Path
import kinuvo.server.plugins.InProcessPlugins
import kinuvo.server.plugins.ServiceContribution
import kinuvo.server.plugins.Installations
import kinuvo.server.plugins.InstallationStore
import kinuvo.server.store.PluginsConfig
import kinuvo.protocol.reflection.DEFAULT_REFLECTION_PROMPT
import kotlin.concurrent.Volatile

internal class FileServerSettings(
    private val files: AgentFiles,
    private val userHome: Path,
    private val store: Store,
    private val external: List<ServerPlugin>,
    private val secrets: Secrets,
    private val hosts: PluginHosts,
    private val inProcess: InProcessPlugins,
    sources: Sources,
    private val updateConfig: ((ServerConfig) -> ServerConfig) -> Unit = files::updateConfig,
) : ServerSettings {
    override var liveVoiceEnabled: Boolean
        get() = files.config().liveVoiceEnabled
        set(value) { updateConfig { it.copy(liveVoiceEnabled = value) } }

    override var imageModel: ProviderModelRef?
        get() = files.config().imageModel
        set(value) { updateConfig { it.copy(imageModel = value) } }

    override var timeZone: TimeZone = files.config().timezone?.let { id -> runCatching { TimeZone.of(id) }.getOrNull() } ?: sources.timeZone()
        set(value) {
            if (value == field) return
            field = value
            updateConfig { it.copy(timezone = value.id) }
        }
    override val reflectionModel get() = files.config().reflection
    override val reflectionEnabled get() = files.knowledgeConfig().reflection
    override val reflectionPrompt get() = files.knowledgeConfig().reflectionPrompt ?: DEFAULT_REFLECTION_PROMPT
    /** The Markdown folder and the provider picked; both change with [saveKnowledgeSettings]. */
    @Volatile private var knowledgeFolder = files.knowledgeRoot(userHome)
    @Volatile private var knowledgeProvider = files.knowledgeConfig().provider
    private val knowledgeSources = listOf(MarkdownKnowledgeSource { knowledgeFolder }) + external.flatMap { it.knowledgeSources }
    val knowledge = Knowledge(
        { knowledgeSource(knowledgeProvider) },
        FileKnowledgeChangeLog(files.knowledgeChanges),
        conventions = { files.knowledgeConventions(knowledgeProvider) },
        updateConventions = { provider, before, content ->
            check(files.knowledgeConventions(provider) == before) { "Conventions changed; review a fresh proposal" }
            writeAtomically(files.conventions(provider), content)
        },
        clock = { sources.clock.now().toEpochMilliseconds() },
    )
    val tasks = Tasks(
        listOf(TaskProvider.of("local", "Kinuvo (built in)", LocalTaskApp(files.localTasks))) + external.flatMap { it.taskProviders },
        FileBoard(files.board),
        config = { files.tasksConfig() },
        agentIds = { store.agents().map { it.id.value }.toSet() },
        today = { sources.clock.todayIn(timeZone) },
        host = { p, options -> external.firstOrNull { p in it.taskProviders }?.let { host(it, p, options) } ?: NoPluginHost },
    )
    override val installations = Installations(inProcess, object : InstallationStore {
        override fun read() = files.config().plugins
        override fun update(transform: (PluginsConfig) -> PluginsConfig) = updateConfig { it.copy(plugins = transform(it.plugins)) }
    }).also { installations -> updateConfig(installations::migrate) }
    private val searchProviders get() = installations.services(ServiceKind.Search)
    private val notificationProviders get() = installations.services(ServiceKind.Notifications)
    override val integrations: Map<Integration, Set<String>> get() {
        val own = mapOf(
            Integration.Secrets to secrets.providers.map { it.scheme }.toSet(),
            Integration.Knowledge to knowledgeSources.map { it.id }.toSet(),
            Integration.Tasks to tasks.providers.map { it.id }.toSet(),
            Integration.Search to searchProviders.map { it.id }.toSet(),
            Integration.Notifications to notificationProviders.map { it.id }.toSet(),
        )
        return (own.entries + external.flatMap { it.integrations.entries }).groupBy({ it.key }, { it.value }).mapValues { (_, v) -> v.flatten().toSet() }
    }

    override fun tasksSetup(): TasksSetup {
        val c = files.tasksConfig()
        val provider = tasks.providers.firstOrNull { it.id == c.provider }
        return TasksSetup(TasksSettings(c.provider, c.lists, c.defaultList, c.startBeforeDays, c.pollMinutes, maskedOptions(provider?.settings?.fields.orEmpty(), c.options)),
            tasks.providers.map { p -> SettingsProvider(p.id, p.name, p.settings, external.firstOrNull { p in it.taskProviders }?.instance) },
            provider?.configuredSecrets(c.options).orEmpty())
    }

    /** Saves [s] once its provider accepts its options; secret options change only through [secretUpdates]. */
    context(_: Raise<TaskError>)
    override suspend fun saveTasksSettings(s: TasksSettings, secretUpdates: Map<String, SecretUpdate>): TasksSetup {
        val options = mergedTaskOptions(s.provider, s.options, secretUpdates)
        val agents = store.agents().map { it.id.value }.toSet()
        s.lists.values.filter { it.isNotEmpty() }.forEach { ensure(it in agents) { TaskError.NoAgent(it) } }
        ensure(s.startBeforeDays in 0..365) { TaskError.Invalid("Start before must be 0 to 365 days") }
        ensure(s.pollMinutes in 1..1440) { TaskError.Invalid("Check every must be 1 to 1440 minutes") }
        files.saveTasksConfig(TasksConfig(s.provider, s.lists, s.defaultList?.ifBlank { null }, s.startBeforeDays, s.pollMinutes, options))
        return tasksSetup()
    }

    context(_: Raise<TaskError>)
    override suspend fun taskProviderLists(ref: TaskProviderRef): List<TaskListInfo> = tasks.providerLists(ref.provider,
        ref.options?.let { mergedTaskOptions(ref.provider, it, ref.secretUpdates) })

    /** [options] over the saved ones; a provider that rejects them (with `require`, as plugins do) is the caller's to fix, an unreadable config is not. */
    context(_: Raise<TaskError>)
    private fun mergedTaskOptions(id: String, options: Map<String, String>, updates: Map<String, SecretUpdate>): Map<String, String> =
        savedTaskOptions(id).let { saved -> try { taskProvider(id).merged(saved, options, updates) } catch (e: IllegalArgumentException) { raise(TaskError.Invalid(e.message ?: "Invalid $id settings")) } }

    context(_: Raise<TaskError>)
    private fun taskProvider(id: String) = tasks.providers.firstOrNull { it.id == id } ?: raise(TaskError.NoProvider(id, tasks.providers.map { it.id }))

    private fun savedTaskOptions(id: String) = files.tasksConfig().takeIf { it.provider == id }?.options.orEmpty()

    override fun knowledgeSetup(): KnowledgeSetup {
        val c = files.knowledgeConfig()
        val options = c.options.mapValues { (k, v) -> masked(k, v) }
        val conventions = knowledgeSources.associate { it.id to files.knowledgeConventions(it.id).trim() }
        return KnowledgeSetup(KnowledgeSettings(c.path, c.reflection, c.provider, options, conventions, c.reflectionPrompt), knowledgeFolder.toString(), knowledgeSources.map { it.id })
    }

    /** Switches provider or Markdown folder (created if missing) from now on; what's already saved stays where it is. */
    context(_: Raise<KnowledgeError>)
    override fun saveKnowledgeSettings(s: KnowledgeSettings): KnowledgeSetup {
        val (path, options) = checked(s)
        s.conventions.keys.forEach { known(it) }
        files.saveKnowledgeConfig(files.knowledgeConfig().copy(
            path = path, reflection = s.reflection, provider = s.provider, options = options,
            reflectionPrompt = s.reflectionPrompt?.trim()?.takeIf { it.isNotEmpty() && it != DEFAULT_REFLECTION_PROMPT },
        ))
        s.conventions.forEach { (provider, text) -> writeAtomically(files.conventions(provider), text.trim().let { if (it.isEmpty()) "" else "$it\n" }) }
        knowledgeFolder = files.knowledgeRoot(userHome).also { it.createDirectories() }
        knowledgeProvider = s.provider
        return knowledgeSetup()
    }

    /** Reads the schema of the Knowledge [s] points at, without saving [s]. */
    override suspend fun testKnowledge(s: KnowledgeSettings): KnowledgeTestResult = try {
        either { checked(s) }.fold({ KnowledgeTestResult(error = it.message) }) { (path, options) ->
            val schema = knowledgeSource(s.provider).configured(options, files.knowledgeRoot(userHome, path)).schema()
            KnowledgeTestResult("${schema.types.size} types, ${schema.properties.size} properties")
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        KnowledgeTestResult(error = secrets.redact(e.message ?: "${e::class.simpleName} (no details)"))
    }

    /** [s]'s folder and options, with unchanged secret options kept from the saved ones; fails on invalid ones. */
    context(_: Raise<KnowledgeError>)
    private fun checked(s: KnowledgeSettings): Pair<String?, Map<String, String>> {
        val path = s.path?.trim()?.ifEmpty { null }
        ensure(path == null || path.startsWith("/") || path.startsWith("~/")) { KnowledgeError.InvalidSettings("Give an absolute folder, or one starting with ~/") }
        val old = files.knowledgeConfig().options
        val options = s.options.mapValues { (k, v) -> if (v == KnowledgeSettings.SECRET) old[k].orEmpty() else v.trim() }.filterValues { it.isNotEmpty() }
        val source = known(s.provider)
        // A provider's checkOptions is a plugin edge that rejects options with require.
        try { source.checkOptions(options) } catch (e: IllegalArgumentException) { raise(KnowledgeError.InvalidSettings(e.message ?: "Invalid ${source.id} settings")) }
        return path to options
    }

    context(_: Raise<KnowledgeError>)
    private fun known(id: String) = knowledgeSources.firstOrNull { it.id == id }
        ?: raise(KnowledgeError.InvalidSettings("No knowledge provider '$id'; available: ${knowledgeSources.joinToString { it.id }}"))

    /** [kind]'s saved settings, with the options its provider's installation holds. */
    private fun serviceConfig(kind: ServiceKind): ServiceSettings {
        val c = files.serviceConfig(kind)
        val provider = serviceProviders(kind).firstOrNull { it.id == c.provider } ?: return c
        return c.copy(options = installations.installed(provider.instance)?.options.orEmpty())
    }

    override fun serviceSetup(kind: ServiceKind): ServiceSetup {
        val c = serviceConfig(kind)
        val providers = serviceProviders(kind)
        val provider = providers.firstOrNull { it.id == c.provider }
        return ServiceSetup(kind, c.copy(options = maskedOptions(provider?.settings?.fields.orEmpty(), c.options)),
            providers.map { p -> SettingsProvider(p.id, p.name, p.settings, p.instance) },
            provider?.configuredSecrets(c.options).orEmpty(),
            providers.associate { p -> p.id to ServiceAccess(p.instance, p.hostAccess, installations.approved(p.instance)) },
            providers.associate { p ->
                val options = installations.installed(p.instance)?.options.orEmpty()
                p.id to ServiceConfiguration(maskedOptions(p.settings.fields, options), p.configuredSecrets(options))
            })
    }

    /** Saves [s] once its provider accepts its options; unchanged secret options are kept. */
    context(_: Raise<ServiceError>)
    override fun saveService(kind: ServiceKind, s: ServiceSettings, secretUpdates: Map<String, SecretUpdate>): ServiceSetup {
        updateConfig { config ->
            val settings = checked(kind, s, secretUpdates, config.plugins)
            val provider = serviceProviders(kind).firstOrNull { it.id == settings.provider }
            if (provider == null) config.service(kind, settings)
            else {
                val current = config.plugins.installations
                val installed = current.firstOrNull { it.instance == provider.instance }
                val updated = installed?.copy(options = settings.options) ?: InstallationConfig(provider.instance, settings.options)
                config.service(kind, settings.copy(options = emptyMap())).copy(plugins = config.plugins.copy(
                    installations = if (installed == null) current + updated else current.map { if (it.instance == provider.instance) updated else it },
                ))
            }
        }
        return serviceSetup(kind)
    }

    /** Tries [p]'s settings (the saved ones when null) without saving them. */
    override suspend fun testService(p: TestServiceParams): ServiceTestResult = try {
        val saved = p.settings ?: serviceConfig(p.kind)
        val updates = if (p.settings == null) {
            val fields = serviceProviders(p.kind).firstOrNull { it.id == saved.provider }?.settings?.fields.orEmpty()
            fields.filter { it.sensitive && it.key in saved.options }.associate { it.key to SecretUpdate.Keep } + p.secretUpdates
        } else p.secretUpdates
        val draft = if (p.settings == null) saved.copy(options = saved.options - updates.keys) else saved
        val s = either { checked(p.kind, draft, updates) }.getOrElse { return ServiceTestResult(error = secrets.redact(it.message)) }
        val provider = s.provider ?: error("Pick a provider first")
        when (p.kind) {
            ServiceKind.Search -> {
                val query = p.input?.ifBlank { null } ?: "Kinuvo personal assistant"
                val results = (configure(p.kind, provider, s.options) as WebSearch).search(query, 3, news = false)
                ServiceTestResult("${results.size} results for \"$query\"" + (results.firstOrNull()?.let { ", first: ${it.title}" } ?: ""))
            }
            ServiceKind.Notifications -> {
                (configure(p.kind, provider, s.options) as Notifier).send(Notification("Kinuvo", p.input?.ifBlank { null } ?: "Notifications from Kinuvo work."))
                ServiceTestResult("Sent")
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ServiceTestResult(error = secrets.redact(e.message ?: "${e::class.simpleName} (no details)"))
    }

    /** The saved web search, or null when none is set up. */
    override fun webSearch(): WebSearch? = configured(ServiceKind.Search) as WebSearch?

    /** The saved notifier, or null when none is set up. */
    override fun notifier(): Notifier? = configured(ServiceKind.Notifications) as Notifier?

    override val pushNotifications get() = files.serviceConfig(ServiceKind.Notifications).push

    private fun configured(kind: ServiceKind): Any? {
        val c = serviceConfig(kind)
        return c.provider?.let { runCatching { configure(kind, it, c.options) }.getOrNull() }
    }

    /** [provider] with [options], reaching only what an admin approved for its installation; testing a draft is no exception. */
    private fun configure(kind: ServiceKind, provider: String, options: Map<String, String>): Any {
        val definition = serviceProviders(kind).firstOrNull { it.id == provider } ?: error("No provider '$provider'")
        definition.checkOptions(options)
        val approved = { installations.approved(definition.instance) }
        return when (kind) {
            ServiceKind.Search -> definition.webSearch(options, hosts, approved)
            ServiceKind.Notifications -> definition.notifier(options, hosts, approved)
        }
    }

    /** [plugin]'s host, granting what [options] for its [provider] let it reach. */
    private fun host(plugin: ServerPlugin, provider: ConfigurableProvider, options: Map<String, String>): PluginHost {
        val grant = provider.grants(plugin.instance, options)
        return hosts.bind(plugin.manifest, plugin.instance) { grant }
    }

    private fun serviceProviders(kind: ServiceKind): List<ServiceContribution> = when (kind) {
        ServiceKind.Search -> searchProviders
        ServiceKind.Notifications -> notificationProviders
    }

    private fun providerIds(kind: ServiceKind) = serviceProviders(kind).map { it.id }

    context(_: Raise<ServiceError>)
    private fun checked(kind: ServiceKind, s: ServiceSettings, updates: Map<String, SecretUpdate>, plugins: PluginsConfig = files.config().plugins): ServiceSettings {
        val provider = s.provider?.ifBlank { null }
        if (provider == null) {
            ensure(s.options.isEmpty() && updates.isEmpty()) { ServiceError.Invalid("Pick a provider before configuring settings") }
            return ServiceSettings(push = s.push)
        }
        val definition = serviceProviders(kind).firstOrNull { it.id == provider }
            ?: raise(ServiceError.Invalid("No provider '$provider'; available: ${providerIds(kind).joinToString()}"))
        // Kept secrets come from the picked provider's own installation, whichever provider was saved before.
        val old = plugins.installations.firstOrNull { it.instance == definition.instance }?.options.orEmpty()
        // A provider's merged is a plugin edge that rejects options with require.
        val options = try { definition.merged(old, s.options, updates) } catch (e: IllegalArgumentException) { raise(ServiceError.Invalid(e.message ?: "Invalid $provider settings")) }
        return ServiceSettings(provider, options, s.push)
    }

    private fun masked(option: String, value: String) = if (secret(option) && value.isNotEmpty() && !SecretReferences.isReference(value)) KnowledgeSettings.SECRET else value

    private fun knowledgeSource(id: String) =
        knowledgeSources.firstOrNull { it.id == id } ?: error("No knowledge provider '$id'; available: ${knowledgeSources.joinToString { it.id }}")

    private fun secret(option: String) = option.contains("key", ignoreCase = true) || option.contains("token", ignoreCase = true)

}
