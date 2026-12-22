package kinuvo.server.jvm

import kinuvo.server.rpc.serverRoutes
import kinuvo.gateways.http.HttpGateway
import kinuvo.gateways.http.httpGateway
import kinuvo.gateways.mcp.McpAccess
import kinuvo.gateways.mcp.McpListener
import kinuvo.gateways.mcp.McpExecutionFactory
import kotlinx.coroutines.*
import kinuvo.server.execution.ExecutionStorage
import kinuvo.server.execution.RoomExecutionRecoveryStore
import kinuvo.server.execution.RoomInboxJournal
import kinuvo.server.execution.remoteLinks
import kinuvo.server.execution.serverToolAgent
import kinuvo.client.TailcatForwarder
import kinuvo.client.UnsupportedTailcatForwarder
import kinuvo.server.plugin.TailcatServing
import kinuvo.server.plugin.TailcatTunnel
import kotlinx.io.files.Path
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.acp.AcpExecutionFactory
import kinuvo.harness.claudecode.ClaudeCodeExecutionFactory
import kinuvo.harness.codex.CodexExecutionFactory
import kinuvo.server.remote.SdkRemote
import kinuvo.harness.remote.RemoteExecutionFactory
import kinuvo.harness.RemoteHarness
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionState
import kinuvo.protocol.session.AttachmentData
import java.io.File
import java.net.InetAddress
import kinuvo.server.ConnectionSecurity
import kinuvo.server.DeviceAuth
import kinuvo.server.gatewayCredential
import kinuvo.server.gatewayPeer
import kinuvo.server.NetworkListener
import kinuvo.server.NetworkSecurity
import kinuvo.server.ServerRuntime
import io.github.oshai.kotlinlogging.KotlinLogging

private val log = KotlinLogging.logger("kinuvo.server")

class JvmServerHost(val harness: JvmAgentRuntime, val auth: DeviceAuth = DeviceAuth { harness.sources.clock.now() }, private val name: String = machineName(), val network: NetworkSecurity = NetworkSecurity(), security: ConnectionSecurity = ConnectionSecurity(), private val tailcat: TailcatServing? = null, forwarder: TailcatForwarder = UnsupportedTailcatForwarder, externalHarness: (ExecutionFactory) -> ExecutionFactory = { it }, remoteHarness: (RemoteHarness) -> RemoteHarness = { it }) {
    private val mcpAccess = McpAccess()
    private val mcpListener = McpListener(mcpAccess)
    private val harnessPolicy = HarnessPolicy { registration, session, kind, call -> harness.composer.decideHarnessCall(registration.serverToolAgent(), session, kind, call) }
    private val executionStorage = ExecutionStorage(harness.files.home)
    private val database = requireNotNull(harness.database) { "A JVM Server host needs its Room database" }
    private val executionRecovery = RoomExecutionRecoveryStore(database)
    private val activity = ProcessActivity("Serving a live voice call")
    private val links = remoteLinks(harness.files.home) { harness.sources.clock.now().toEpochMilliseconds() }
    val runtime: ServerRuntime = ServerRuntime(harness, auth, serverRoutes(), name,
        remoteLinks = links, remoteHarness = { remoteHarness(RemoteExecutionFactory(SdkRemote(links::link, harness.serverId, forwarder, links::tunnel), it)) }, security = security, prepareAttachment = ::prepareAttachment, keepAwake = activity::hold,
        executionRegistry = executionStorage.registry, localHarnesses = setOf("acp", "claude-code", "codex"), executionFactory = externalHarness(McpExecutionFactory(LocalExecutionRouter(
            AcpExecutionFactory(harness.sources, persistAttachment = ::persistExecutionAttachment, policy = harnessPolicy),
            ClaudeCodeExecutionFactory(harness.sources.dispatchers.io, harnessPolicy),
            CodexExecutionFactory(harness.sources.dispatchers.io, harnessPolicy, File(harness.files.home.toString(), "codex-homes")),
        ), harness, mcpAccess, { mcpListener.url })), executionStorage = executionRecovery, inboxJournal = RoomInboxJournal(database))
    private suspend fun persistExecutionAttachment(state: ExecutionState, data: AttachmentData) = runtime.persistExecutionAttachment(state, data)
    private val gatewayScope = CoroutineScope(SupervisorJob() + harness.sources.dispatchers.default)
    private val gateway = HttpGateway(runtime.operations, gatewayScope, clock = harness.sources.clock)
    private val listener = NetworkListener(runtime, auth, network, gateway = { admit -> httpGateway(admit, resolve = { gatewayCredential() }, peer = { gatewayPeer() }) { gateway } })
    private var tailcatListener: NetworkListener? = null

    private val tailcatLock = Mutex()
    private var tailcatTunnel: TailcatTunnel? = null
    private var tailcatPort: Int? = null
    val tailcatEnabled get() = auth.tailcatActive

    init { tailcat?.let { api -> auth.offlineTailcatRevoke = { api.revoke(tailcatState(), it) } } }

    suspend fun shareTailcat(enabled: Boolean) = tailcatLock.withLock { setTailcat(enabled) }

    private suspend fun setTailcat(enabled: Boolean) {
        withContext(harness.sources.dispatchers.io + NonCancellable) {
            if (enabled && tailcatTunnel == null) {
                val port = tailcatPort ?: startTailcatListener().also { tailcatPort = it }
                val tunnel = tailcatApi().serve(tailcatState(), port, name)
                tailcatTunnel = tunnel
                auth.tailcat(tunnel)
            } else if (!enabled) {
                auth.tailcat(null)
                try { tailcatTunnel?.close() } finally { tailcatTunnel = null }
            }
        }
    }

    suspend fun resetTailcat() = tailcatLock.withLock {
        val enabled = tailcatEnabled
        setTailcat(false)
        withContext(harness.sources.dispatchers.io) { tailcatApi().reset(tailcatState()) }
        if (enabled) setTailcat(true)
    }

    private fun tailcatApi() = checkNotNull(tailcat) { "Tailcat is not available in this build" }

    fun tailcatState() = Path(harness.files.home.toString(), "tailcat")

    private suspend fun startTailcatListener(): Int {
        check(tailcatListener == null)
        val listener = NetworkListener(runtime, auth, NetworkSecurity(trustedProxies = emptySet()), remoteOnly = true,
            gateway = { admit -> httpGateway(admit, resolve = { gatewayCredential() }, peer = { gatewayPeer() }) { gateway } })
        val port = listener.start("127.0.0.1", emptyList())
        tailcatListener = listener
        return port
    }

    private var started = false
    private var advertised: LocalServer? = null

    val gatewayPort: Int? get() = listener.boundPort.takeIf { networkStarted }
    private var networkStarted = false

    suspend fun start(host: String = "0.0.0.0", port: Int = DEFAULT_PORT, schedule: Boolean = true): Int = start(host, listOf(port), schedule)
    suspend fun start(host: String, ports: List<Int>, schedule: Boolean = true): Int {
        startRuntime(schedule)
        return startNetwork(host, ports)
    }

    suspend fun startRuntime(schedule: Boolean = true) {
        check(!started) { "Server already started" }
        started = true
        try {
            mcpListener.start()
            executionStorage.migrate(harness.log, executionRecovery).forEach { log.error { it } }
            runtime.start(schedule)
        } catch (e: Throwable) {
            withContext(NonCancellable) {
                mcpListener.stop()
                try { runtime.close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
            }
            throw e
        }
    }

    suspend fun startNetwork(host: String = "0.0.0.0", ports: List<Int> = listOf(DEFAULT_PORT)): Int {
        check(started) { "Start the runtime before its network listener" }
        check(!networkStarted) { "Server already listening" }
        return try { listener.start(host, ports).also { networkStarted = true } }
        catch (e: Throwable) {
            withContext(NonCancellable) {
                try { listener.stop() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
                try { stop() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
            }
            throw e
        }
    }
    fun advertise() {
        check(networkStarted) { "Start the network listener before advertising it" }
        val host = listener.boundHost.takeUnless { it == "0.0.0.0" || it == "::" } ?: "127.0.0.1"
        val local = LocalServer(host, listener.boundPort, auth.sessionToken(), ProcessHandle.current().pid())
        LocalServer.write(harness.files.home, local)
        advertised = local
    }
    companion object {
        const val DEFAULT_PORT = 8787
        val EMBEDDED_PORTS = (DEFAULT_PORT..DEFAULT_PORT + 4).toList()
    }
    fun stop() = runBlocking {
        try {
            advertised?.let { if (LocalServer.read(harness.files.home) == it) LocalServer.delete(harness.files.home) }
            tailcatLock.withLock { setTailcat(false) }
            tailcatListener?.stop()
            tailcatListener = null
            mcpListener.stop()
            listener.stop()
            networkStarted = false
            gatewayScope.cancel()
        } finally {
            runtime.close()
        }
    }
}

/** What clients call this Server until they give it an alias. */
private fun machineName() = runCatching { InetAddress.getLocalHost().hostName.substringBefore('.') }.getOrNull()?.takeIf { it.isNotBlank() && it != "localhost" } ?: "kinuvo"
