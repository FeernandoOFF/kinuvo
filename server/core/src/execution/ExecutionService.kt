package kinuvo.server.execution

import kinuvo.harness.AgentDoc
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.RemoteHarness
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.Admin
import kinuvo.server.AgentRuntime
import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.server.AccessError
import kinuvo.server.AgentError
import kinuvo.server.ExecutionError
import kinuvo.server.SessionError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Harness connections, external Agents, remote links and the Agent list that merges them with native Agents. */
class ExecutionService internal constructor(
    private val harness: AgentRuntime,
    private val admin: Admin,
    private val registry: ExecutionRegistry,
    private val external: ExecutionCoordinator,
    private val dispatch: AgentExecution,
    private val management: Mutex,
    private val factory: ExecutionFactory,
    private val remote: RemoteHarness?,
    private val remoteLinks: RemoteLinks,
    private val invites: RemoteInvites,
    private val gateway: RemoteGateway,
    private val serverName: String,
    private val capabilities: () -> ServerCapabilities,
    private val sequence: () -> Long,
    private val announce: suspend (ExecutionCatalog, List<AgentInfo>) -> Unit,
) {
    suspend fun checkHarness(config: HarnessConnection): ExecutionProbe {
        val probe = try {
            withTimeoutOrNull(30_000) { factory.probe(config) }
                ?: ExecutionProbe(ExecutionReadiness(true, false, "Harness check timed out", "unavailable"))
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            ExecutionProbe(ExecutionReadiness(true, false, "Harness check timed out", "unavailable"))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            ExecutionProbe(ExecutionReadiness(true, false, e.message ?: "Harness check failed", "unavailable"))
        }
        management.withLock {
            if (registry.catalog().connections.any { it.config == config }) {
                if (probe.readiness.online) registry.online(config.id)
                else registry.offline(config.id, probe.readiness.reason ?: "Unavailable", probe.readiness.reasonCode ?: "unavailable")
                catalogChanged()
            }
        }
        return probe
    }

    suspend fun catalogChanged() { announce(registry.catalog(), agents()) }

    suspend fun catalog() = registry.catalog()

    context(_: Raise<SessionError>)
    suspend fun resume(id: String) = management.withLock { external.resume(SessionId(id)) }

    suspend fun closeExecution(id: String) = management.withLock { external.closeExecution(SessionId(id)) }

    context(_: Raise<SessionError>, _: Raise<AgentError>)
    suspend fun snapshot(id: String) = dispatch.snapshot(SessionId(id))

    /** Deciding any Approval takes management access, however the answer is shaped. */
    context(_: Raise<AccessError>)
    suspend fun respond(answer: RespondParams, management: Boolean, deviceId: String? = null): Boolean {
        val externalSession = external.owns(answer.sessionId)
        val pending = if (externalSession) external.snapshot(answer.sessionId).pending else harness.log.pending(answer.sessionId)
        val request = pending.firstOrNull { it.id == answer.requestId }
        if (!management) {
            val approving = answer.answer is InteractionAnswer.Approval ||
                request is PendingInteraction.Approval || request is PendingInteraction.HarnessApproval
            if (approving) raise(AccessError.ManagementRequired)
        }
        return dispatch.answer(answer).also { answered ->
            if (answered && request != null) {
                val authority = if (externalSession || request is PendingInteraction.HarnessApproval) InteractionAuthority.Harness else InteractionAuthority.Kinuvo
                harness.log.appendToOwner(answer.sessionId, SessionEntry.InteractionResolved(answer.requestId.value, request.summary(), answer.answer.decision(), deviceId, authority))
            }
        }
    }

    suspend fun grant(grant: ExposureGrant): String {
        require(grant.agentIds.all { id -> if (registry.registration(id) != null) registry.configured(id).connection !is ExecutionConnection.Remote else harness.store.agents().any { it.id == id } }) { "Only installed source execution Agents may be exposed" }
        val phone = remoteLinks.grant(grant.id)?.phone
        return remoteLinks.grant(grant).also { invites.forget(grant.id, phone) }
    }

    fun grants() = remoteLinks.grants()

    fun revoke(id: String) {
        val phone = remoteLinks.grant(id)?.phone
        remoteLinks.revoke(id)
        invites.forget(id, phone)
    }

    /** Whether this Server can make private-tunnel invites now. */
    val tunnelInvites get() = invites.available

    /** Whether this Server can link another through a private-tunnel invite. */
    val tunnelJoin get() = remote?.tunnelSupported == true

    /** A private-tunnel invite for the link code [id], which one Server can use to link this one without an address. */
    context(_: Raise<ExecutionError>)
    fun invite(id: String): ExposureInvite {
        if (remoteLinks.grant(id)?.phone != null) raise(ExecutionError.AlreadyLinked)
        if (!invites.available) raise(ExecutionError.TunnelOff)
        return invites.invite(id) ?: raise(ExecutionError.TunnelOff)
    }

    /** A tunnel connection learns who it is once it authenticates with a link code. */
    fun linkedConnected(token: String, peer: String?) = invites.connected(token, peer)

    context(_: Raise<ExecutionError>)
    suspend fun joinRemote(join: JoinRemoteLink) {
        val remote = remote ?: raise(ExecutionError.NoRemoteServers)
        if (!remote.tunnelSupported) raise(ExecutionError.TunnelUnsupported)
        suspend fun ensureFree() {
            val connections = registry.catalog().connections.filter { (it.config.connection as? ExecutionConnection.Remote)?.serverId == join.id }
            if (connections.any { external.inUse(it.config.id) }) raise(ExecutionError.ConnectionInUse)
        }
        management.withLock { ensureFree() }
        val tunnel = remote.join(join.invite, serverName)
        management.withLock { ensureFree(); remoteLinks.saveTunnel(join.id, tunnel.link, tunnel.token) }
    }

    context(_: Raise<ExecutionError>)
    suspend fun saveRemoteLink(link: SaveRemoteLink) = management.withLock {
        val connections = registry.catalog().connections.filter { (it.config.connection as? ExecutionConnection.Remote)?.serverId == link.id }
        if (connections.any { external.inUse(it.config.id) }) raise(ExecutionError.ConnectionInUse)
        remoteLinks.save(link)
    }

    context(_: Raise<ExecutionError>)
    suspend fun discoverRemote(id: String) = (remote ?: raise(ExecutionError.NoRemoteServers)).discover(id)

    context(_: Raise<ExecutionError>)
    suspend fun remoteExecution(token: String, call: RemoteExecutionCall) = gateway.call(token, call)

    context(_: Raise<ExecutionError>)
    suspend fun saveConnection(config: HarnessConnection): HarnessConnectionStatus {
        val saved = management.withLock {
            if (external.inUse(config.id)) raise(ExecutionError.ConnectionInUse)
            registry.save(config).also { catalogChanged() }
        }
        if (config.connection !is ExecutionConnection.Remote) return saved
        val probe = checkHarness(config)
        return saved.copy(readiness = probe.readiness)
    }

    context(_: Raise<ExecutionError>)
    suspend fun deleteConnection(id: String) = management.withLock {
        if (external.inUse(id)) raise(ExecutionError.ConnectionInUse)
        registry.removeConnection(id).also { catalogChanged() }
    }

    context(_: Raise<ExecutionError>)
    suspend fun registerAgent(registration: AgentRegistration) = management.withLock {
        val existing = registry.registration(registration.id)
        if (existing != null && external.agentInUse(existing.id)) raise(ExecutionError.AgentInUse)
        if (harness.store.agents().any { it.id == registration.id }) raise(ExecutionError.NativeAgentId)
        registry.register(registration).also { external.restore(it.id); catalogChanged() }
    }

    context(_: Raise<ExecutionError>)
    suspend fun unregisterAgent(id: String) = management.withLock {
        val agent = registry.registration(AgentId(id))
        if (agent != null && external.agentInUse(agent.id)) raise(ExecutionError.AgentInUse)
        external.archive(AgentId(id))
        registry.removeAgent(AgentId(id)).also { catalogChanged() }
    }

    suspend fun agents(): List<AgentInfo> = admin.agents() + externalAgents()

    context(_: Raise<AgentError>)
    suspend fun agentDetails(id: AgentId): AgentDetails =
        external.registrationOrArchived(id)?.let { a ->
            val acp = a.remoteAgentId == null
            AgentDetails(externalInfo(a), AgentSettings("", "", "", "external"),
                if (acp) harness.docs.read(a.id, AgentDoc.Identity) else "",
                if (acp) harness.docs.read(a.id, AgentDoc.Soul) else "",
                managed = true, cwd = a.cwd, remoteAgentId = a.remoteAgentId)
        } ?: admin.details(admin.agent(id))

    context(_: Raise<AgentError>)
    suspend fun updateAgent(p: UpdateAgentParams): AgentDetails = management.withLock {
        if (external.registrationOrArchived(p.agentId) == null) return@withLock admin.update(p)
        if (registry.registration(p.agentId) == null) raise(AgentError.NotFound(p.agentId))
        require(registry.configured(p.agentId).connection is ExecutionConnection.Acp) { "Agent settings belong to the remote Server" }
        require(p == UpdateAgentParams(p.agentId, identity = p.identity, soul = p.soul)) { "Only Identity and Soul are editable for ACP Agents" }
        p.identity?.let { harness.docs.write(p.agentId, AgentDoc.Identity, it) }
        p.soul?.let { harness.docs.write(p.agentId, AgentDoc.Soul, it) }
        agentDetails(p.agentId)
    }

    context(_: Raise<ExecutionError>, _: Raise<AgentError>)
    suspend fun createAgent(p: CreateAgentParams): AgentInfo {
        if (registry.catalog().agents.any { it.id == p.agentId }) raise(ExecutionError.ReservedAgentId)
        return admin.create(p)
    }

    context(_: Raise<AgentError>)
    suspend fun sessionCapabilities(p: CapabilitiesParams): SessionCapabilities {
        val registration = external.registrationOrArchived(p.agentId)
        return if (registration == null) harness.composer.capabilities(admin.agent(p.agentId), p.sessionId, p.settings, capabilities(), sequence())
        else external.capabilities(p.agentId, p.sessionId, externalInfo(registration).readiness, capabilities(), sequence())
    }

    suspend fun externalAgents(): List<AgentInfo> =
        (registry.catalog().agents + external.archives()).distinctBy { it.id }.map { externalInfo(it) }

    suspend fun externalInfo(a: AgentRegistration): AgentInfo {
        val c = registry.catalog().connections.firstOrNull { it.config.id == a.connectionId }
        if (registry.registration(a.id) == null) return AgentInfo(a.id, a.name, "external", a.avatar, ExecutionKind.Acp, a.connectionId, readiness = ExecutionReadiness(true, false, "Agent registration archived", "archived"))
        requireNotNull(c)
        return AgentInfo(a.id, a.name, "external", a.avatar, when (c.config.connection) { is ExecutionConnection.Acp -> ExecutionKind.Acp; is ExecutionConnection.Remote -> ExecutionKind.Remote; ExecutionConnection.BuiltIn -> ExecutionKind.Native }, a.connectionId, c.config.host ?: serverName, c.readiness)
    }
}

private fun PendingInteraction.summary(): String = when (this) {
    is PendingInteraction.Approval -> reason ?: toolCallName
    is PendingInteraction.Questions -> title ?: questions.firstOrNull()?.label.orEmpty()
    is PendingInteraction.HarnessApproval -> title
    is PendingInteraction.OpenLink -> message
    is PendingInteraction.Unsupported -> message
    is PendingInteraction.Connect -> "Connect $server"
}

private fun InteractionAnswer.decision(): String = when (this) {
    is InteractionAnswer.Approval -> when (decision) {
        ApprovalDecision.AllowOnce -> "allow_once"
        ApprovalDecision.AllowForSession -> "allow_session"
        ApprovalDecision.AlwaysAllow -> "always_allow"
        is ApprovalDecision.Deny -> "deny"
    }
    is InteractionAnswer.Questions -> if (answers == null) "declined" else "answered"
    is InteractionAnswer.Harness -> (answer as? JsonPrimitive)?.contentOrNull ?: (answer as? JsonObject)?.let { (it["optionId"] as? JsonPrimitive)?.contentOrNull } ?: "answered"
    is InteractionAnswer.Connect -> if (connected) "connected" else "not_connected"
}
