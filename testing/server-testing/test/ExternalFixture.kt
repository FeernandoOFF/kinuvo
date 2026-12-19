package kinuvo.testing.server

import arrow.core.raise.Raise
import kinuvo.harness.ExecutionBroker
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionState
import kinuvo.harness.HarnessGates
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.*
import kinuvo.server.RunObservers
import kinuvo.server.Runs
import kinuvo.server.SessionLog
import kinuvo.server.execution.ExecutionBindings
import kinuvo.server.execution.ExecutionRecoveryStore
import kinuvo.server.execution.ExecutionRegistry
import kinuvo.server.execution.ExternalTurns
import kinuvo.sources.IdSource
import kinuvo.testing.fixedSources
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private object NoFactory : ExecutionFactory {
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession = error("No factory")
}

/** An external Session's durable bindings and the runner that runs its turns, wired as the Server wires them. */
internal class ExternalFixture(
    registry: ExecutionRegistry,
    factory: ExecutionFactory?,
    scope: CoroutineScope,
    val log: SessionLog,
    recovery: ExecutionRecoveryStore,
    ids: IdSource = fixedSources().ids,
    observers: RunObservers = RunObservers(),
    drainTimeout: Duration = 10.seconds,
    harnessIdle: Duration = 10.minutes,
    policyAdmission: suspend (kinuvo.harness.Agent, SessionSettings, HarnessGates) -> String? = { _, _, _ -> null },
    readinessChanged: suspend () -> Unit = {},
) {
    val bindings = ExecutionBindings(registry, factory, log, recovery, readinessChanged = readinessChanged, policyAdmission = policyAdmission)
    val runs = Runs(log, CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + CoroutineExceptionHandler { _, _ -> }), factory ?: NoFactory, ids, observers, harnessIdle = harnessIdle, remote = { _, session -> bindings.remotePort(session) }, drainTimeout = drainTimeout).also { bindings.runs = it }
    val turns = ExternalTurns(bindings, runs, log)

    suspend fun send(p: SendParams, report: SessionEntry.ToolReport? = null, kind: Runs.Kind = if (report != null) Runs.Kind.Wake else Runs.Kind.User,
        onRejected: suspend (kinuvo.harness.ExecutionRejected) -> Unit = {}, onStopped: suspend () -> Unit = {}, commit: suspend (SendResult, suspend () -> Unit) -> Unit = { _, write -> write() }) =
        turns.send(p, report, kind, onRejected, onStopped, commit)
    suspend fun create(agentId: AgentId) = bindings.create(agentId)
    fun stop(id: SessionId) = runs.stop(id)
    fun isActive(id: SessionId) = runs.isActive(id)
    suspend fun join(id: SessionId) = runs.join(id)
    suspend fun delete(agent: AgentId, id: SessionId) = bindings.delete(agent, id)
    context(_: Raise<SessionError>)
    suspend fun resume(id: SessionId): ExecutionSnapshot = bindings.resume(id)
    suspend fun closeExecution(id: SessionId) = bindings.closeExecution(id)
    suspend fun reload() = bindings.reload()
    suspend fun recover() = bindings.recover()
    suspend fun close() { bindings.close(); runs.shutdown() }
    suspend fun owns(id: SessionId) = bindings.owns(id)
    suspend fun record(id: SessionId) = bindings.record(id)
    suspend fun pendingRemoteRuns(id: SessionId) = bindings.pendingRemoteRuns(id)
    suspend fun answer(answer: RespondParams) = bindings.answer(answer)
    suspend fun discard(id: SessionId) = bindings.discard(id)
    suspend fun snapshot(id: SessionId) = bindings.snapshot(id)
    suspend fun agentInUse(agentId: AgentId) = bindings.agentInUse(agentId)
    suspend fun capabilities(agentId: AgentId, sessionId: SessionId?, readiness: kinuvo.protocol.execution.ExecutionReadiness, server: kinuvo.protocol.capability.ServerCapabilities, seq: Long) = bindings.capabilities(agentId, sessionId, readiness, server, seq)
    suspend fun clampModes(agent: kinuvo.harness.Agent, settings: SessionSettings, sessionId: SessionId? = null) = bindings.clampModes(agent, settings, sessionId)
}
