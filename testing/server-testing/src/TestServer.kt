package kinuvo.testing.server

import kinuvo.gateways.http.HttpGateway
import kinuvo.gateways.http.httpGateway
import kinuvo.server.gatewayCredential
import kinuvo.server.gatewayPeer
import kotlin.time.Clock
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.sources.Sources
import kinuvo.sources.system
import kinuvo.server.rpc.serverRoutes
import kinuvo.client.KinuvoClient
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.RemoteHarness
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.builtin.NativeExecutionFactory
import kinuvo.server.remote.SdkRemote
import kinuvo.harness.remote.RemoteExecutionFactory
import kinuvo.server.plugin.ServerPlugin
import kinuvo.server.store.AgentFiles
import kinuvo.server.store.knowledgeConfig
import kinuvo.server.store.saveKnowledgeConfig
import kinuvo.server.DeviceAuth
import kinuvo.server.AgentRuntime
import kinuvo.server.NetworkListener
import kinuvo.server.ServerInstallation
import kinuvo.server.ServerRuntime
import kinuvo.server.execution.ExecutionRegistry
import kinuvo.server.execution.RoomInboxJournal
import kinuvo.server.execution.RoomExecutionRecoveryStore
import kinuvo.server.execution.ExecutionRecoveryStore
import kinuvo.server.ConnectionSecurity
import kinuvo.server.storage.KinuvoDatabase
import java.util.concurrent.ConcurrentHashMap
import kinuvo.server.execution.RemoteLinks
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.ModelScript
import kinuvo.harness.builtin.AgentModel
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.model.PromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.computer.ComputerRequest
import kinuvo.protocol.computer.ComputerResult
import kinuvo.protocol.device.DeviceToolKind
import kinuvo.protocol.device.DeviceToolStatus
import kinuvo.client.DirectTransport
import kotlinx.serialization.json.JsonElement
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.OperationRuntime
import kinuvo.protocol.runtime.BootstrapRuntime
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.UpdateSessionParams
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path

/**
 * The real [ServerRuntime] on a temporary home, with a [ModelScript] for a model and no platform plugins. Clients reach it
 * through direct runtime ports (recorded by [spy]) or, for transport tests, HTTP/SSE from [listen].
 */
class TestServer private constructor(
    val home: Path,
    val harness: AgentRuntime,
    val runtime: ServerRuntime,
    val auth: DeviceAuth,
    val script: ModelScript,
    val harnesses: List<FakeHarness>,
    val prompts: PromptLog,
    private val temporary: TemporaryDirectories,
    /** Kept open until [stop] so late writes after the runtime closed still land. */
    private val database: KinuvoDatabase? = null,
) : AutoCloseable {
    private val clients = mutableListOf<KinuvoClient>()
    private var listener: NetworkListener? = null
    private val networkScope = CoroutineScope(SupervisorJob() + harness.sources.dispatchers.default)
    private val manager by lazy {
        KinuvoClient("local://test-server", "test-manager", timeZone = "UTC", transport = transport(auth.sessionToken(), record = false))
            .also { synchronized(clients) { clients += it } }
    }
    private var managing = false

    val spy = RequestSpy()

    /** The code a new Device pairs with; asking again after one pairs gives a fresh one. */
    val pairingCode: String get() = auth.currentPairingCode()

    /** Pairs a Device and returns its token, for clients that start already authenticated. */
    suspend fun pairDevice(name: String = "test-device"): String =
        requireNotNull(auth.authenticate(name, null, pairingCode)) { "Pairing was refused" }

    fun transport(token: String = "", record: Boolean = true): DirectTransport {
        val operations = runtime.operations
        val port = object : OperationRuntime by operations, BootstrapRuntime by (operations as BootstrapRuntime) {
            override suspend fun invoke(operation: String, params: JsonElement, credential: Credential, stream: String?, request: String?): Outcome<JsonElement> {
                if (record) spy.record(operation, params, stream)
                return operations.invoke(operation, params, credential, stream, request)
            }
        }
        return DirectTransport(port, token, backgroundScoped = true, clock = harness.sources.clock, dispatcher = harness.sources.dispatchers.default)
    }

    /** A client that pairs with [pairingCode], or authenticates with [token]; call `connect()` on it. */
    fun client(
        device: String = "test-device",
        token: String? = null,
        deviceTools: () -> Set<DeviceToolKind> = { emptySet() },
        computer: suspend (ComputerRequest) -> ComputerResult = { ComputerResult(DeviceToolStatus.Unsupported) },
    ): KinuvoClient =
        KinuvoClient("local://test-server", device, pairingCode = if (token == null) pairingCode else null,
            timeZone = "UTC", deviceTools = deviceTools, computer = computer, transport = transport(token.orEmpty()))
            .also { synchronized(clients) { clients += it } }

    /**
     * Starts a Session of Agent [agentId] through the Server, as a management Device would, unseen by [spy]. With a
     * [prompt] the turn starts at once, so a script that waits for an Approval or a question leaves it pending.
     */
    suspend fun startSession(agentId: AgentId, prompt: String? = null, title: String? = null): SessionInfo {
        if (!managing) { manager.connect(); managing = true }
        val session = manager.call(SessionOperations.Create, AgentRef(agentId))
        if (prompt == null) return session
        manager.call(ChatOperations.Send, SendParams(agentId, session.id, prompt))
        return if (title == null) session else manager.call(SessionOperations.Update, UpdateSessionParams(agentId, session.id, title = title))
    }

    /** Starts listening on loopback, on [port] if it is free and otherwise any port, and returns the HTTP base URL; clients on it are not seen by [spy]. */
    suspend fun listen(port: Int? = null): String {
        val network = listener ?: httpListener(runtime, auth, networkScope, harness.sources.clock).also { listener = it }
        val bound = network.start("127.0.0.1", listOfNotNull(port))
        return "http://127.0.0.1:$bound"
    }

    suspend fun stop() {
        synchronized(clients) { clients.toList() }.forEach { it.dispose() }
        listener?.stop()
        networkScope.cancel()
        runtime.close()
        database?.close()
        temporary.close()
    }

    override fun close() = runBlocking { stop() }

    companion object {
        /** Its queries run on their own threads, so closing a Server blocks no scheduler the database would need. */
        private fun memoryDatabase() = KinuvoDatabase.inMemory(Dispatchers.Default)

        /** In-memory databases of the given homes, kept across [close] so a Server restarted on its [home] finds its Sessions. */
        private val restartable = ConcurrentHashMap<String, KinuvoDatabase>()

        /** A handle to [home]'s in-memory database, shared with any [TestServer] already running on it, to inspect or seed rows between restarts. */
        fun sharedDatabase(home: Path): KinuvoDatabase = restartable.getOrPut(Path(home, KinuvoDatabase.FILE_NAME).toString()) { memoryDatabase() }.retained()

        /**
         * Starts a Server on a fresh temporary home (or [home]), seeded by [scenario] before it serves. [script] sets up the
         * model's answers, [plugins] adds what a test needs beyond the built-in tools, Tasks and Knowledge, and [harnesses]
         * are the external harnesses the Server can run Agents on, once [scenario] registers them. [diskDatabase] uses SQLite files across restarts. With [schedule] the Server also
         * runs Routines and Tasks; [prompts] records what the built-in harness is asked to run. [sources] replaces the real clock, ids and dispatchers (a virtual-time bundle makes timers deterministic); [modelDelayMillis] delays
         * every streamed frame, to widen a run's live window for tests of events while a run is still in progress.
         */
        suspend fun start(
            home: Path? = null,
            plugins: List<ServerPlugin> = emptyList(),
            script: ModelScript.() -> Unit = {},
            harnesses: List<FakeHarness> = emptyList(),
            schedule: Boolean = false,
            toolFreeRemote: Boolean = false,
            executionFactory: ((AgentRuntime) -> ExecutionFactory)? = null,
            scenario: suspend Scenario.() -> Unit = {},
            modelDelayMillis: Long = 0,
            recovery: (ExecutionRecoveryStore) -> ExecutionRecoveryStore = { it },
            sources: Sources = Sources.system(),
            diskDatabase: Boolean = false,
            security: ConnectionSecurity = ConnectionSecurity(),
        ): TestServer {
            val temporary = TemporaryDirectories()
            val directory = home ?: Path(temporary.create("kinuvo-test-server").toString())
            val files = AgentFiles(directory)
            files.saveKnowledgeConfig(files.knowledgeConfig().copy(reflection = false))
            val modelScript = ModelScript().apply(script)
            var database: KinuvoDatabase? = null
            val dependencies = ServerInstallation.assemble(files, plugins = plugins, modelSources = { plugins.filterIsInstance<FakeModels>().flatMap { it.modelSources } }, userHome = directory, sources = sources,
                database = { path -> (if (diskDatabase) KinuvoDatabase.open(path.toString(), sources.dispatchers.io) else if (home == null) memoryDatabase() else restartable.getOrPut(path.toString()) { memoryDatabase() }).also { database = it }.retained() })
            val prompts = PromptLog()
            val models = { plugins.filterIsInstance<FakeModels>().flatMap { it.modelSources } }
            fun model(): AgentModel = modelScript.model.let { m -> if (modelDelayMillis <= 0) m else m.copy(executor = DelayedExecutor(m.executor, modelDelayMillis)) }
            val harness = AgentRuntime(dependencies, { NativeExecutionFactory(it, models, { model() }).recording(prompts) }, unmanagedModels = true)
            val registry = ExecutionRegistry()
            val recoveryStore = recovery(RoomExecutionRecoveryStore(requireNotNull(database)))
            try {
                Scenario(harness, directory, registry, recoveryStore).scenario()
                val auth = DeviceAuth { dependencies.sources.clock.now() }
                val links = RemoteLinks({ sources.clock.now().toEpochMilliseconds() })
                val runtime = ServerRuntime(harness, auth, serverRoutes(), "Test Server", security = security, remoteLinks = links, remoteHarness = { RemoteExecutionFactory(SdkRemote(links::link, harness.serverId), it).let { adapter -> if (toolFreeRemote) adapter.withToolFreeFixture() else adapter } }, executionRegistry = registry, executionStorage = recoveryStore, inboxJournal = RoomInboxJournal(requireNotNull(database)),
                    executionFactory = executionFactory?.invoke(harness) ?: harnesses.takeIf { it.isNotEmpty() }?.let(::FakeHarnesses))
                runtime.start(schedule = schedule)
                withContext(sources.dispatchers.default) {
                    withTimeout(5_000) { while (registry.catalog().connections.any { it.readiness.reasonCode == "checking" }) delay(10) }
                }
                return TestServer(directory, harness, runtime, auth, modelScript, harnesses, prompts, temporary = temporary, database = database.takeIf { home == null || diskDatabase })
            } catch (e: Throwable) {
                try { harness.close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
                try { database.takeIf { home == null || diskDatabase }?.close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
                try { temporary.close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
                throw e
            }
        }
    }
}

/** Delays every streamed frame of [inner] by [delayMs], to simulate a slow model. */
private class DelayedExecutor(private val inner: PromptExecutor, private val delayMs: Long) : PromptExecutor() {
    override fun executeStreaming(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>) =
        inner.executeStreaming(prompt, model, tools).onEach { delay(delayMs) }
    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
        delay(delayMs)
        return inner.execute(prompt, model, tools)
    }
    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = inner.moderate(prompt, model)
    override fun close() = inner.close()
}

/** Lets the database's real threads finish while virtual time stands still: runs [pump] until [condition] holds. */
suspend fun settleUntil(pump: () -> Unit = {}, condition: suspend () -> Boolean) {
    repeat(500) {
        if (condition()) return
        pump()
        withContext(Dispatchers.Default) { delay(10) }
    }
}

/** A loopback HTTP listener for tests that supply their own runtime and routes. */
fun httpListener(runtime: ServerRuntime, auth: DeviceAuth, scope: CoroutineScope, clock: Clock): NetworkListener {
    val gateway = HttpGateway(runtime.operations, scope, clock = clock)
    return NetworkListener(runtime, auth, gateway = { admit ->
        httpGateway(admit, resolve = { gatewayCredential() }, peer = { gatewayPeer() }) { gateway }
    })
}

/** Only for a controlled source fixture that offers no executable tools. */
fun RemoteHarness.withToolFreeFixture(): RemoteHarness = object : RemoteHarness by this {
    override fun gates(config: HarnessConnection, mode: String?) =
        HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
}
