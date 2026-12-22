package kinuvo.server.execution

import kinuvo.harness.AgentDoc
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.RemoteHarness
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.Tolerance
import kinuvo.server.Admin
import kinuvo.server.AgentRuntime
import arrow.core.getOrElse
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise
import kinuvo.protocol.WireErrorCode
import kinuvo.server.AccessError
import kinuvo.server.ServerError
import kinuvo.server.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val CLAUDE_CODE = "claude-code"
private const val CODEX = "codex"

/** Harness connections, external Agents, remote links and the Agent list that merges them with native Agents. */
class ExecutionService internal constructor(
    private val harness: AgentRuntime,
    private val admin: Admin,
    private val registry: ExecutionRegistry,
    private val external: ExecutionBindings,
    private val dispatch: AgentExecution,
    private val management: Mutex,
    private val factory: ExecutionFactory,
    private val remote: RemoteHarness?,
    private val remoteLinks: RemoteLinks,
    private val invites: RemoteInvites,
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

    suspend fun catalogChanged() { announce(catalog(), agents()) }

    suspend fun catalog() = registry.catalog().let { catalog ->
        catalog.copy(connections = catalog.connections.map { status ->
            val gates = factory.gates(status.config)
            status.copy(capabilities = status.capabilities.copy(
                policyTolerances = if (gates.unproven.isEmpty()) Tolerance.entries.map { it.id }.toSet() else emptySet(),
                options = status.capabilities.options.mapNotNull { option ->
                    if (option.category != HarnessOptionCategory.MODE) option else {
                        val values = option.values.filter { modeAllowed(it.id, factory.gates(status.config, it.id)) }
                        option.copy(values = values).takeIf { values.isNotEmpty() }
                    }
                },
            ))
        })
    }

    context(_: Raise<ExecutionError>)
    suspend fun resume(id: String): ExecutionSnapshot {
        val session = ownedSession(id)
        return guarded { mapped { management.withLock { external.resume(session) } } }.also { dispatch.deliver(session) }
    }

    context(_: Raise<ExecutionError>)
    suspend fun closeExecution(id: String) {
        val session = ownedSession(id)
        guarded { management.withLock { external.closeExecution(session) } }
    }

    context(_: Raise<ExecutionError>)
    suspend fun snapshot(id: String): ExecutionSnapshot = mapped { dispatch.snapshot(SessionId(id)) }

    context(_: Raise<ExecutionError>)
    private suspend fun ownedSession(id: String) = SessionId(id).also { if (!external.isBound(it)) raise(ExecutionError.NotFound("Unknown Session")) }

    /** Another family's failure, such as a Session or Agent that isn't there, keeps its code and message. */
    context(_: Raise<ExecutionError>)
    private inline fun <A> mapped(block: context(Raise<ServerError>) () -> A): A = either(block).getOrElse { raise(it.asExecution()) }

    private fun ServerError.asExecution(): ExecutionError = this as? ExecutionError ?: when (code) {
        WireErrorCode.InvalidParams -> ExecutionError.Invalid(message)
        WireErrorCode.NotFound -> ExecutionError.NotFound(message)
        WireErrorCode.Conflict -> ExecutionError.Conflict(message)
        else -> ExecutionError.Failed(message)
    }

    /** Failures a caller should see: a `require` is [ExecutionError.Invalid], a `check` is [ExecutionError.Failed]; anything else is unexpected. */
    context(_: Raise<ExecutionError>)
    private inline fun <A> guarded(block: () -> A): A = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: ServerException) {
        raise(e.error.asExecution())
    } catch (e: IllegalArgumentException) {
        raise(ExecutionError.Invalid(e.message ?: "Invalid request"))
    } catch (e: IllegalStateException) {
        raise(ExecutionError.Failed(e.message ?: "The request failed"))
    }

    /** [guarded] for a call that reaches another Server, where any failure to do so is [ExecutionError.Failed]. */
    context(_: Raise<ExecutionError>)
    private suspend inline fun <A> reaching(block: () -> A): A = try {
        guarded(block)
    } catch (e: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        raise(ExecutionError.Failed("The other Server did not answer in time"))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        raise(ExecutionError.Failed(e.message ?: "The other Server is unreachable"))
    }

    /** Deciding any Approval takes management access, however the answer is shaped. */
    context(_: Raise<SessionError>)
    suspend fun respond(answer: RespondParams, management: Boolean, deviceId: String? = null): Boolean {
        if (!management) {
            val pending = harness.log.pending(answer.sessionId)
            val approving = answer.answer is InteractionAnswer.Approval ||
                pending.any { p -> p.id == answer.requestId && (p is PendingInteraction.Approval || p is PendingInteraction.HarnessApproval) }
            if (approving) raise(SessionError.ManagementRequired)
        }
        return dispatch.answer(answer.copy(answeredBy = deviceId))
    }

    context(_: Raise<SessionError>)
    suspend fun respondBatch(params: RespondBatchParams, management: Boolean, deviceId: String? = null) =
        dispatch.answerBatch(params, management, deviceId)

    context(_: Raise<ExecutionError>)
    suspend fun grant(grant: ExposureGrant): String = guarded {
        require(grant.agentIds.all { id -> if (registry.registration(id) != null) registry.configured(id).connection !is ExecutionConnection.Remote else harness.store.agents().any { it.id == id } }) { "Only installed source execution Agents may be exposed" }
        val phone = remoteLinks.grant(grant.id)?.phone
        remoteLinks.grant(grant).also { invites.forget(grant.id, phone) }
    }

    fun grants() = remoteLinks.grants()

    suspend fun revoke(id: String) {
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
    suspend fun invite(id: String): ExposureInvite {
        val grant = remoteLinks.grant(id) ?: raise(ExecutionError.NotFound("Link code not found"))
        if (grant.phone != null) raise(ExecutionError.AlreadyLinked)
        if (!invites.available) raise(ExecutionError.TunnelOff)
        return invites.invite(id) ?: raise(ExecutionError.TunnelOff)
    }

    /** A tunnel connection learns who it is once it authenticates with a link code. */
    suspend fun linkedConnected(token: String, peer: String?) = invites.connected(token, peer)

    context(_: Raise<ExecutionError>)
    suspend fun joinRemote(join: JoinRemoteLink) {
        val remote = remote ?: raise(ExecutionError.NoRemoteServers)
        if (!remote.tunnelSupported) raise(ExecutionError.TunnelUnsupported)
        suspend fun ensureFree() {
            val connections = registry.catalog().connections.filter { (it.config.connection as? ExecutionConnection.Remote)?.serverId == join.id }
            if (connections.any { external.inUse(it.config.id) }) raise(ExecutionError.ConnectionInUse)
        }
        management.withLock { ensureFree() }
        val tunnel = reaching { remote.join(join.invite, serverName) }
        management.withLock { ensureFree(); guarded { remoteLinks.saveTunnel(join.id, tunnel.link, tunnel.token) } }
    }

    context(_: Raise<ExecutionError>)
    suspend fun saveRemoteLink(link: SaveRemoteLink) = management.withLock {
        val connections = registry.catalog().connections.filter { (it.config.connection as? ExecutionConnection.Remote)?.serverId == link.id }
        if (connections.any { external.inUse(it.config.id) }) raise(ExecutionError.ConnectionInUse)
        guarded { remoteLinks.save(link) }
    }

    context(_: Raise<ExecutionError>)
    suspend fun discoverRemote(id: String) = (remote ?: raise(ExecutionError.NoRemoteServers)).let { reaching { it.discover(id) } }

    context(_: Raise<ExecutionError>)
    suspend fun saveConnection(config: HarnessConnection): HarnessConnectionStatus {
        val saved = management.withLock {
            if (external.inUse(config.id)) raise(ExecutionError.ConnectionInUse)
            if (config.connection is ExecutionConnection.ClaudeCode && !capabilities().offers(Integration.Harness, CLAUDE_CODE)) raise(ExecutionError.Invalid("Claude Code isn't available on this Server"))
            if (config.connection is ExecutionConnection.Codex && !capabilities().offers(Integration.Harness, CODEX)) raise(ExecutionError.Invalid("Codex isn't available on this Server"))
            guarded { registry.save(config) }.also { catalogChanged() }
        }
        if (config.connection !is ExecutionConnection.Remote) return saved
        val probe = checkHarness(config)
        return saved.copy(readiness = probe.readiness)
    }

    context(_: Raise<ExecutionError>)
    suspend fun deleteConnection(id: String) = management.withLock {
        if (external.inUse(id)) raise(ExecutionError.ConnectionInUse)
        guarded { registry.removeConnection(id) }.also { catalogChanged() }
    }

    context(_: Raise<ExecutionError>)
    suspend fun registerAgent(registration: AgentRegistration) = management.withLock {
        val existing = registry.registration(registration.id)
        if (existing != null && external.agentInUse(existing.id)) raise(ExecutionError.AgentInUse)
        if (harness.store.agents().any { it.id == registration.id }) raise(ExecutionError.NativeAgentId)
        guarded { registry.register(registration) }.also { external.restore(it.id); catalogChanged() }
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
        ensure(registry.configured(p.agentId).connection.localExternal) { AgentError.Invalid("Agent settings belong to the remote Server") }
        ensure(p == UpdateAgentParams(p.agentId, identity = p.identity, soul = p.soul)) { AgentError.Invalid("Only Identity and Soul are editable for external Agents") }
        p.identity?.let { harness.docs.write(p.agentId, AgentDoc.Identity, it) }
        p.soul?.let { harness.docs.write(p.agentId, AgentDoc.Soul, it) }
        agentDetails(p.agentId)
    }

    context(_: Raise<AgentError>)
    suspend fun createAgent(p: CreateAgentParams): AgentInfo {
        if (registry.catalog().agents.any { it.id == p.agentId }) raise(AgentError.ReservedId)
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
        return AgentInfo(a.id, a.name, "external", a.avatar, when (c.config.connection) { is ExecutionConnection.Acp -> ExecutionKind.Acp; is ExecutionConnection.ClaudeCode -> ExecutionKind.ClaudeCode; is ExecutionConnection.Codex -> ExecutionKind.Codex; is ExecutionConnection.Remote -> ExecutionKind.Remote; ExecutionConnection.BuiltIn -> ExecutionKind.Native }, a.connectionId, c.config.host ?: serverName, c.readiness)
    }
}

