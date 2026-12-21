package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.protocol.board.TaskError
import kinuvo.sources.Sources
import kinuvo.sources.system
import kinuvo.testing.fixedSources
import kotlin.random.Random

import kinuvo.testing.testClock

import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.harness.AgentDoc
import kinuvo.harness.AgentDocs
import kinuvo.harness.ModelChoice
import kinuvo.harness.ModelSelection
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.plugin.Notifier
import kinuvo.harness.builtin.plugin.*
import kinuvo.server.plugin.*
import kinuvo.harness.builtin.*
import kinuvo.server.artifacts.*
import kinuvo.harness.builtin.knowledge.*
import kinuvo.server.knowledge.*
import kinuvo.server.routines.*
import kinuvo.server.skills.*
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.store.Store
import kinuvo.server.tasks.*
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.WebSearch
import kinuvo.server.plugin.VoiceProviders
import kinuvo.testing.harness.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.artifact.*
import kinuvo.protocol.board.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.model.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.service.*
import kinuvo.protocol.session.*
import kinuvo.protocol.settings.*
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kinuvo.server.providers.ModelProvider
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

internal class RuntimeFixture(plugins: List<ServerPlugin> = emptyList(), private val providers: List<ModelProvider> = emptyList(), closeNetwork: () -> Unit = {}, voice: VoiceProviders = VoiceProviders(), taskApp: TaskApp? = null, secrets: Secrets = Secrets(), val sources: Sources = fixedSources().copy(dispatchers = Sources.system().dispatchers), database: KinuvoDatabase? = null) {
    private val clock: () -> Long = { sources.clock.now().toEpochMilliseconds() }
    val agent = Agent(AgentId("test"), "Test", AgentConfig(provider = "test", model = "tools", tools = emptyList()))
    val transcripts: Store = TestHome(sources, database).store
    /** Sessions whose metadata reads fail, as a broken store would. */
    var unreadable = emptySet<SessionId>()
    /** Wraps every single-entry append, to fail it before or after it lands. */
    var appends: suspend (SessionEntry, suspend () -> Unit) -> Unit = { _, write -> write() }
    /** Told after each read of a Session's entries. */
    var reads: () -> Unit = {}
    val store = object : Store by transcripts {
        override suspend fun entries(agentId: AgentId, sessionId: SessionId) = transcripts.entries(agentId, sessionId).also { reads() }
        override suspend fun append(agentId: AgentId, sessionId: SessionId, entry: SessionEntry) = appends(entry) { transcripts.append(agentId, sessionId, entry) }
        override suspend fun agents() = listOf(agent)
        override suspend fun session(agentId: AgentId, sessionId: SessionId) = if (sessionId in unreadable) error("Session store unavailable") else transcripts.session(agentId, sessionId).copy(settings = transcripts.entries(agentId, sessionId).filterIsInstance<SessionEntry.Settings>().lastOrNull()?.settings ?: SessionSettings())
    }
    val documents = mutableMapOf<AgentDoc, String>()
    val docs = object : AgentDocs {
        override suspend fun read(agentId: AgentId, doc: AgentDoc) = documents[doc].orEmpty()
        override suspend fun write(agentId: AgentId, doc: AgentDoc, text: String) { documents[doc] = text }
        override suspend fun update(agentId: AgentId, doc: AgentDoc, transform: (String) -> String): String = transform(read(agentId, doc)).also { write(agentId, doc, it) }
    }
    val skills = object : SkillRepository {
        override suspend fun all(agent: Agent) = emptyList<Skill>()
        override suspend fun content(skill: Skill): String = error("No Skills")
        override suspend fun resources(skill: Skill, limit: Int) = emptyList<String>()
        override suspend fun readFile(skill: Skill, path: String): String = error("No Skills")
        override suspend fun save(agent: Agent, scope: ConfigScope, name: String, content: String, files: Map<String, String>) { require(name != "bad") { "Invalid skill name 'bad'" }; error("No Skills") }
        override suspend fun exists(agent: Agent, scope: ConfigScope, name: String) = false
        override suspend fun delete(agent: Agent, scope: ConfigScope, name: String) = false
    }
    var rules = TrustRules()
    var serverRules = TrustRules()
    val trust = object : TrustRulesRepository {
        override suspend fun get(agentId: AgentId) = rules
        override suspend fun update(agentId: AgentId, transform: (TrustRules) -> TrustRules) { rules = transform(rules) }
        override suspend fun server() = serverRules
        override suspend fun updateServer(transform: (TrustRules) -> TrustRules) { serverRules = transform(serverRules) }
    }
    var reflectionConfig = kinuvo.server.store.ReflectionConfig()
    var push = true
    var providerTest = ServiceTestResult(error = "Pick a provider first")
    val settings = object : ServerSettings {
        override var liveVoiceEnabled = false
        override var timeZone: TimeZone = sources.timeZone()
        override val reflectionModel get() = reflectionConfig
        override val reflectionEnabled = true
        override val reflectionPrompt = DEFAULT_REFLECTION_PROMPT
        override val integrations = mapOf(Integration.Knowledge to setOf("markdown"), Integration.Tasks to setOf("local"))
        override fun tasksSetup() = TasksSetup(TasksSettings(), listOf(SettingsProvider("local")))
        context(_: Raise<TaskError>)
        override suspend fun saveTasksSettings(s: TasksSettings, secretUpdates: Map<String, SecretUpdate>): TasksSetup = error("Not used")
        context(_: Raise<TaskError>)
        override suspend fun taskProviderLists(ref: TaskProviderRef): List<TaskListInfo> = tasks.providerLists(ref.provider)
        override fun knowledgeSetup() = KnowledgeSetup(KnowledgeSettings(), "", emptyList())
        context(_: Raise<KnowledgeError>)
        override fun saveKnowledgeSettings(s: KnowledgeSettings): KnowledgeSetup = error("Not used")
        override suspend fun testKnowledge(s: KnowledgeSettings): KnowledgeTestResult = error("Not used")
        override fun serviceSetup(kind: ServiceKind) = ServiceSetup(kind, ServiceSettings(push = push), emptyList())
        context(_: Raise<ServiceError>)
        override fun saveService(kind: ServiceKind, s: ServiceSettings, secretUpdates: Map<String, SecretUpdate>): ServiceSetup {
            if (s.provider == null && s.options.isNotEmpty()) raise(ServiceError.Invalid("Pick a provider before configuring settings"))
            return serviceSetup(kind)
        }
        override suspend fun testService(p: TestServiceParams) = providerTest
        override fun webSearch(): WebSearch? = null
        override fun notifier(): Notifier? = null
        override val pushNotifications get() = push
    }
    private var savedRoutines = emptyList<Routine>()
    var routineStorageFailure: Exception? = null
    val routines = Routines(object : RoutineRepository {
        override suspend fun get(agentId: AgentId) = savedRoutines
        override suspend fun update(agentId: AgentId, transform: (List<Routine>) -> List<Routine>): List<Routine> {
            routineStorageFailure?.let { throw it }
            return transform(savedRoutines).also { savedRoutines = it }
        }
    }, docs, defaultZone = { settings.timeZone }, clock = clock, random = sources.random)
    val artifactData = mutableMapOf<String, ArtifactData>()
    val artifacts = Artifacts(object : ArtifactRepository {
        override suspend fun list() = artifactData.values.map { it.info }
        override suspend fun get(id: String) = artifactData[id]
        override suspend fun save(info: ArtifactInfo, content: String) { artifactData[info.id] = ArtifactData(info, content) }
        override suspend fun delete(id: String) = artifactData.remove(id) != null
        override suspend fun files(id: String) = emptyMap<String, Long>()
        override suspend fun readFile(id: String, path: String, offset: Long, length: Int): ByteArray? = null
        override suspend fun writeFile(id: String, path: String, bytes: ByteArray) = error("Not used")
        override suspend fun deleteFile(id: String, path: String) = false
    }, sources.random, clock)
    val knowledge = Knowledge({ error("No Knowledge source") }, object : KnowledgeChangeLog {
        override suspend fun add(change: KnowledgeChange) = error("Not used")
        override suspend fun list(limit: Int) = emptyList<KnowledgeChange>()
        override suspend fun get(id: String): KnowledgeChange? = null
        override suspend fun markUndone(id: String) = error("Not used")
    }, clock = clock)
    val tasks = Tasks(listOfNotNull(taskApp?.let { TaskProvider.of("local", "Local", it) }), object : BoardRepository {
        override suspend fun get() = emptyMap<String, TaskState>()
        override suspend fun update(transform: (Map<String, TaskState>) -> Map<String, TaskState>) = error("Not used")
    }, { TasksConfig() }, { setOf(agent.id.value) }, { sources.clock.now().toLocalDateTime(sources.timeZone()).date })
    var progress = emptyMap<SessionId, Int>()
    var catalogReads = 0
    val resources = ServerResources(plugins, closeNetwork = closeNetwork)
    var fetch: (WebSearch?) -> Tool = { error("Web fetch must be injected") }
    val dependencies = RuntimeDependencies(store, docs, skills, trust, routines, artifacts, knowledge, tasks,
        object : Attachments {
            override fun upload(params: UploadAttachmentParams): Attachment { requireNotNull(attachmentMimeType(params.name)) { "Unsupported file type: ${params.name}" }; error("Not used") }
            override fun get(id: String): Attachment = error("Not used")
            override fun download(id: String): AttachmentData = error("Not used")
            override fun bytes(attachment: Attachment): ByteArray = error("Not used")
        }, settings, secrets, object : ReflectionProgress {
            override fun get() = progress
            override fun save(progress: Map<SessionId, Int>) { this@RuntimeFixture.progress = progress }
        }, "in-memory-server", resources, providers, {
            catalogReads++
            ModelsCatalog(providers.map { ProviderModels(it.id, it.name, it.models(), false) })
        }, { fetch(it) }, voice = voice, sources = sources, database = database)
    fun runtime(model: AgentModel? = null, features: Set<ServerFeature> = BUILT_IN_FEATURES) =
        testRuntime(dependencies, { providers.filterIsInstance<ModelSource>() }, model?.let { { _: AgentConfig -> it } }, builtInFeatures = features)
}

internal fun testRuntime(
    dependencies: RuntimeDependencies,
    sources: () -> List<ModelSource> = { emptyList() },
    modelFactory: ((AgentConfig) -> AgentModel)? = null,
    builtInFeatures: Set<ServerFeature> = BUILT_IN_FEATURES,
    routineApprovalWait: Duration = 30.minutes,
) = AgentRuntime(dependencies, { NativeExecutionFactory(it, sources, modelFactory) }, builtInFeatures = builtInFeatures, routineApprovalWait = routineApprovalWait, unmanagedModels = modelFactory != null)

/** [Reflection.turn] run on the built-in harness's Reflection graph with [model]. */
internal suspend fun Reflection.reflect(agent: Agent, model: AgentModel, sessionId: SessionId, entries: List<SessionEntry>, prompt: String = DEFAULT_REFLECTION_PROMPT, review: ReflectionRevision? = null, tracing: AgentTracing? = null): ReflectionResult {
    val run = turn(agent, sessionId, entries, prompt, review)
    runReflection(run, ModelChoice(agent, ModelSelection(agent.config.copy(model = model.model.id), null), model.modelClient()), sessionId, tracing, fixedSources())
    return run.finish()
}
