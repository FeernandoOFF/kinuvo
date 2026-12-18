package kinuvo.harness.remote

import kinuvo.server.plugin.Remote
import kinuvo.server.plugin.RemoteFailure
import kinuvo.harness.messageText
import kinuvo.harness.*
import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.uuid.Uuid

/** KMP adapter; polling stays the host default until ADR 0055's conformance gate. */
class RemoteExecutionFactory(
    private val remote: Remote,
    private val readiness: suspend (String, Boolean, String) -> Unit = { _, _, _ -> },
    private val viewEnabled: Boolean = false,
) : RemoteHarness {
    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates.Unproven

    override val tunnelSupported get() = remote.tunnelSupported
    override suspend fun join(invite: String, device: String) = remote.join(invite, device)
    override suspend fun discover(linkId: String): RemoteExecutionResult {
        val client = remote.connect(linkId)
        try { return client.poll(RemoteExecutionCall()) }
        finally { client.close() }
    }

    override suspend fun probe(config: HarnessConnection): ExecutionProbe {
        val remote = config.connection as? ExecutionConnection.Remote ?: return ExecutionProbe(ExecutionReadiness(true, false, "Not a remote connection", "unsupported"))
        return try { discover(remote.serverId); ExecutionProbe(ExecutionReadiness(true, true)) }
        catch (e: CancellationException) { throw e }
        catch (e: RemoteFailure) { ExecutionProbe(ExecutionReadiness(true, false, e.message, e.code)) }
        catch (_: Exception) { ExecutionProbe(ExecutionReadiness(true, false, "Remote Server unavailable", "host_offline")) }
    }

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession =
        open(config, registration, state, broker, scope, HarnessSink {}, state.store)

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession =
        open(config, registration, binding.state, binding.broker, binding.scope, binding.events, binding.store)

    private suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope, events: HarnessSink, store: RunStore?): ExecutionSession {
        if (viewEnabled) return openRemoteView(remote, readiness, config, registration, state, broker, scope, events, requireNotNull(store) { "A Remote view needs atomic checkpoints" })
        val remote = config.connection as ExecutionConnection.Remote
        val client = try { this.remote.connect(remote.serverId) } catch (e: RemoteFailure) { readiness(config.id, false, "access_revoked"); throw e }
        val lane = EventLane(events).also { it.start(scope) }
        try {
            val agentId = requireNotNull(registration.remoteAgentId)
            val previous = state.snapshot().externalSessionId
            val snapshot = if (previous == null) requireNotNull(client.poll(RemoteExecutionCall(AgentId(agentId), action = "create")).snapshot)
            else try {
                requireNotNull(client.poll(RemoteExecutionCall(AgentId(agentId), SessionId(previous), "snapshot")).snapshot)
            } catch (e: RemoteFailure) {
                if (e.code == WireErrorCode.Forbidden || e.code == WireErrorCode.NotFound) readiness(config.id, false, "access_revoked")
                throw IllegalStateException("The source Server no longer grants this Session", e)
            }
            val sessionId = snapshot.sessionId
            if (previous != null) check(snapshot.phase == ExecutionPhase.Idle && snapshot.pending.isEmpty()) { "The source Session is still working; resume when it is idle" }
            state.reference(sessionId.value)
            val commands = Mutex()
            val committed = mutableMapOf<String, ExecutionMessage>()
            if (previous != null) snapshot.messages.forEach { committed[it.id] = it }
            var pending = emptyList<PendingInteraction>()
            var activeTurn = false
            var sourceStarted = false
            var turnId: RunId? = null
            var lostSent = false
            var retired = false
            var submission = 0L
            val real = state.boundSink()
            val sink = object : ExecutionSink {
                override suspend fun publish(event: AgentEvent) {
                    real.publish(event)
                    val run = turnId ?: return
                    if (event is AgentEvent.RunFinished || event is AgentEvent.RunError) return
                    lane.send(HarnessEvent.Output(run, event))
                }
                override suspend fun commit(entries: List<SessionEntry>) {
                    real.commit(entries)
                    turnId?.let { lane.send(HarnessEvent.Commit(it, entries)) }
                }
            }
            fun beginTurn(requested: RunId?) {
                turnId = requested ?: RunId("remote:${state.generation}:${Uuid.random()}")
                lane.send(HarnessEvent.TurnStarted(requested))
            }
            fun endTurn(outcome: RunEndOutcome) {
                turnId?.let { lane.send(HarnessEvent.TurnTerminal(it, outcome)) }
                turnId = null
                activeTurn = false
            }
            suspend fun lose() {
                retired = true
                val first = !lostSent
                lostSent = true
                try { broker.lost() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
                finally { if (first) lane.send(HarnessEvent.Lost("Harness connection lost")) }
            }
            /** Marks the binding retired under the admission lock, so no submit gets past a loss the poller is about to report. */
            suspend fun retire() = commands.withLock { retired = true }
            suspend fun finishCancelled(runId: RunId) {
                val draft = state.live().entries
                if (draft.isNotEmpty())
                    sink.commit(listOf(SessionEntry.Notice(runId.value, "remote_output_unconfirmed", "The source cancelled this turn.", draft)))
                sink.publish(AgentEvent.RunFinished(runId, cancelled = true))
            }
            suspend fun reconcile(snapshot: ExecutionSnapshot) {
                require(committed.keys.all { key -> snapshot.messages.any { it.id == key } }) { "Remote committed history disappeared" }
                val fresh = snapshot.messages.filter { it.id !in committed }
                require(snapshot.messages.none { committed[it.id]?.let { old -> old != it } == true }) { "Remote committed history changed" }
                pending.filter { old -> snapshot.pending.none { it.id == old.id } }.forEach { state.resolve(it.id) }
                snapshot.pending.filter { request -> pending.none { it.id == request.id } }.forEach { state.request(it) }
                pending = snapshot.pending
                if (snapshot.phase == ExecutionPhase.Lost) { lose(); return }
                if (fresh.isNotEmpty() || snapshot.phase != ExecutionPhase.Idle) {
                    sourceStarted = true
                    if (!activeTurn) { beginTurn(null); activeTurn = true; sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running)) }
                    val entries = remoteEntries(fresh, state.generation)
                    if (snapshot.phase == ExecutionPhase.Idle) {
                        val runId = requireNotNull(turnId)
                        val stopReason = snapshot.stopReason
                        val outcome = if (stopReason?.startsWith("error:") == true) {
                            sink.commit(listOf(SessionEntry.Notice(runId.value, "remote_execution_failed", stopReason.removePrefix("error:"), entries)))
                            sink.publish(AgentEvent.RunError(runId, stopReason.removePrefix("error:")))
                            RunEndOutcome.Failed(stopReason.removePrefix("error:"))
                        } else {
                            sink.commit(entries)
                            if (stopReason == "cancelled") { finishCancelled(runId); RunEndOutcome.Cancelled }
                            else { sink.publish(AgentEvent.RunFinished(runId)); RunEndOutcome.Completed }
                        }
                        endTurn(outcome)
                        fresh.forEach { committed[it.id] = it }
                        sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                    } else {
                        entries.forEach { sink.publish(AgentEvent.ExecutionEntryChanged(it)) }
                        sink.publish(AgentEvent.ExecutionPhaseChanged(snapshot.phase))
                    }
                } else if (activeTurn && sourceStarted && snapshot.phase == ExecutionPhase.Idle) {
                    val runId = requireNotNull(turnId)
                    val draft = state.live().entries
                    val outcome = if (snapshot.stopReason == "cancelled") { finishCancelled(runId); RunEndOutcome.Cancelled }
                    else if (draft.isNotEmpty() || snapshot.stopReason?.startsWith("error:") == true) {
                        sink.commit(listOf(SessionEntry.Notice(runId.value, "remote_output_unconfirmed", "The source ended this turn without confirming its live output.", draft)))
                        sink.publish(AgentEvent.RunError(runId, "Source output was not confirmed"))
                        RunEndOutcome.Failed("Source output was not confirmed")
                    } else { sink.publish(AgentEvent.RunFinished(runId)); RunEndOutcome.Completed }
                    endTurn(outcome)
                    sink.publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Idle))
                }
            }
            reconcile(snapshot)
            val polling = scope.launch(start = CoroutineStart.ATOMIC) {
                try {
                    while (isActive) {
                        delay(200)
                        if (client.status == Remote.Status.Online) {
                            val observed = commands.withLock { submission }
                            val snapshot = try {
                                requireNotNull(withTimeout(10_000) {
                                    client.poll(RemoteExecutionCall(AgentId(agentId), sessionId, "snapshot"))
                                }.snapshot)
                            }
                            catch (e: RemoteFailure) { if (e.code != WireErrorCode.Unavailable) throw e; readiness(config.id, false, "host_offline"); null }
                            catch (_: TimeoutCancellationException) { readiness(config.id, false, "host_offline"); null }
                            if (snapshot != null) {
                                val phase = commands.withLock {
                                    if (observed != submission) return@withLock null
                                    try { reconcile(snapshot) } catch (e: Throwable) { retired = true; throw e }
                                    snapshot.phase
                                }
                                if (phase != null && phase != ExecutionPhase.Lost) readiness(config.id, true, "")
                            }
                        } else if (client.status == Remote.Status.Rejected) {
                            readiness(config.id, false, "access_revoked")
                            throw IllegalStateException("Remote access revoked")
                        } else readiness(config.id, false, "host_offline")
                    }
                } catch (e: CancellationException) {
                    // Still active: the sink cancelled itself, so the run can't be ended and the binding is retired.
                    if (isActive) { retire(); lose() }
                    throw e
                }
                catch (_: Exception) {
                    retire()
                    runCatching { sink.commit(listOf(SessionEntry.Notice("remote-history:${state.generation}", "remote_history_unavailable", "The source could not confirm its execution history.", state.live().entries))) }
                    lose(); client.close()
                } finally { withContext(NonCancellable) { client.close() } }
            }
            return object : ExecutionSession {
                override val capabilities = ExecutionCapabilities(resume = true, cancel = true, questions = true, approvals = true)
                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = commands.withLock {
                    require(input.attachments.isEmpty()) { "Remote attachments are unsupported" }
                    check(!retired) { "The source connection is lost" }
                    if (activeTurn) throw ExecutionRejected("The source is already running a turn")
                    submission++
                    try {
                        client.poll(RemoteExecutionCall(AgentId(agentId), sessionId, "send", messageText(input.text, input.inputs), surfaceAction = input.action))
                    } catch (e: RemoteFailure) {
                        when (e.code) {
                            WireErrorCode.InvalidParams, WireErrorCode.NotFound, WireErrorCode.Forbidden, WireErrorCode.Conflict ->
                                throw ExecutionRejected(e.message ?: "Remote prompt rejected", e)
                            else -> throw e
                        }
                    }
                    beginTurn(input.runId)
                    sourceStarted = false
                    activeTurn = true
                    ExecutionAcceptance()
                }
                /** The source has no steering channel, so [steering] is left to the runner for the next turn. */
                override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance = prompt(input)
                override suspend fun cancel() { commands.withLock { client.poll(RemoteExecutionCall(AgentId(agentId), sessionId, "cancel")) } }
                override suspend fun respond(requestId: InteractionId, answer: InteractionAnswer): Boolean {
                    val accepted = client.poll(RemoteExecutionCall(AgentId(agentId), sessionId, "answer", requestId = requestId, answer = answer)).accepted
                    if (accepted) state.resolve(requestId)
                    return accepted
                }
                override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) { respond(requestId, answer) }
                override suspend fun close() { try { polling.cancelAndJoin() } finally { client.close(); lane.close() } }
            }
        } catch (e: Throwable) { client.close(); lane.close(); throw e }
    }
}

internal fun remoteEntries(messages: List<ExecutionMessage>, generation: String): List<SessionEntry> =
    messages.flatMap { m ->
        if (m.role == "user") emptyList() else {
            val native = m.payload?.let { runCatching { ProtocolJson.decodeFromJsonElement(SessionEntry.serializer(), it) }.getOrNull() }
            val entries = if (native != null) listOf(native) else transcript(ExecutionSnapshot(SessionId(""), messages = listOf(m)))
            entries.flatMap { entry -> if (entry is SessionEntry.ToolResult && entry.attachments.isNotEmpty()) listOf(
                entry.copy(attachments = emptyList()),
                SessionEntry.Notice("remote-media:$generation:${entry.id}", "unsupported_content", "Attachments on the source Server cannot be transferred through this connection."),
            ) else listOf(entry) }.map { entry -> when (entry) {
                is SessionEntry.AssistantMessage -> entry.copy(messageId = "remote:$generation:${m.id}")
                is SessionEntry.Reasoning -> entry.copy(messageId = "remote:$generation:${m.id}")
                is SessionEntry.ToolCall -> entry.copy(id = ToolCallId("remote:$generation:${entry.id}"))
                is SessionEntry.ToolResult -> entry.copy(id = ToolCallId("remote:$generation:${entry.id}"))
                else -> entry
            } }
        }
    }
