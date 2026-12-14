package kinuvo.server

import arrow.core.getOrElse
import arrow.core.raise.Raise
import arrow.core.raise.context.either
import arrow.core.raise.context.raise
import kinuvo.harness.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.voice.*
import kinuvo.server.execution.*
import kinuvo.server.plugin.AgentProgress
import kinuvo.server.plugin.LiveCall
import kinuvo.server.plugin.LiveCallException
import kinuvo.server.plugin.VoiceContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Starts a live call for a connection: the call talks, and hands the Agent's work to its Session. */
internal class LiveCallBridge(
    private val harness: AgentRuntime,
    private val voice: VoiceService,
    private val executions: ExecutionRegistry,
    private val execution: ExecutionService,
    private val admin: Admin,
    private val dispatch: AgentExecution,
    private val runs: Runs,
    private val keepAwake: () -> AutoCloseable,
) {
    /**
     * The provider creates the call from the Device's offer, and the session runs once the Device attaches. When [attach] refuses
     * it, its holder is gone, so the provider's call ends unrun.
     */
    context(_: Raise<VoiceError>)
    suspend fun start(p: LiveCallParams, scope: CoroutineScope, emit: (LiveCallUpdate) -> Boolean, attach: (LiveCallSession) -> Boolean): LiveCallAnswer {
        val provider = voice.providers.liveCalls ?: raise(VoiceError.NoLiveVoice)
        if (p.offerSdp.isBlank() || p.offerSdp.length > MAX_SDP_CHARS) raise(VoiceError.Invalid("Invalid call offer"))
        val (registration, context) = prepare(p.agentId, p.sessionId)
        var acquired: LiveCall? = null
        var attached = false
        try {
            val started = try {
                withTimeout(START_TIMEOUT_MILLIS) { provider.start(context, p.offerSdp).also { acquired = it.call } }
            } catch (e: LiveCallException) { raise(VoiceError.CallFailed(e.message ?: "Couldn't start the call.")) }
            catch (e: TimeoutCancellationException) { raise(VoiceError.CallFailed("Couldn't start the call. Check the Server's connection.")) }
            currentCoroutineContext().ensureActive()
            val session = LiveCallSession(started.call, scope, emit, askAgent(p.agentId, p.sessionId, registration),
                record = { entry -> harness.store.append(p.agentId, p.sessionId, entry) }, keepAwake = keepAwake,
                wallClock = { harness.sources.clock.now().toEpochMilliseconds() })
            if (!scope.isActive || !attach(session)) raise(VoiceError.CallFailed("The connection that started the call ended."))
            session.start()
            attached = true
            return LiveCallAnswer(session.id, started.answerSdp)
        } finally {
            // Capture the provider's result inside the timeout: cancellation can discard it before withTimeout returns.
            if (!attached) acquired?.let { call ->
                withContext(NonCancellable) { runCatching { withTimeoutOrNull(END_TIMEOUT_MILLIS) { call.dispose() } } }
            }
        }
    }

    context(_: Raise<VoiceError>)
    private suspend fun prepare(agentId: AgentId, sessionId: SessionId): Pair<AgentRegistration?, VoiceContext> {
        val registration = executions.registration(agentId)
        val name = either<AgentError, String> { registration?.let { execution.externalInfo(it).name } ?: admin.agent(agentId).name }
            .getOrElse { raise(if (it is AgentError.NotFound) VoiceError.NoAgent(it.id) else error("Unexpected $it")) }
        dispatch.snapshot(agentId, sessionId)
        return registration to voiceContext(name, harness.store.entries(agentId, sessionId))
    }

    /** Runs the Session's Agent on [task], reporting its progress, and returns its reply. */
    private fun askAgent(agentId: AgentId, sessionId: SessionId, registration: AgentRegistration?): suspend (String, suspend (AgentProgress) -> Unit) -> String = ask@{ task, progress ->
        if (registration != null) {
            try {
                return@ask withTimeout(300_000) {
                    val before = harness.store.entries(agentId, sessionId).size
                    val updates = VoiceAgentProgress(dispatch.snapshot(agentId, sessionId))
                    dispatch.send(SendParams(agentId = agentId, sessionId = sessionId, text = task, voice = true))
                    var snapshot = dispatch.snapshot(agentId, sessionId)
                    updates.update(snapshot).forEach { progress(it) }
                    while (snapshot.phase == ExecutionPhase.Running || snapshot.phase == ExecutionPhase.RequiresAction) {
                        delay(100)
                        snapshot = dispatch.snapshot(agentId, sessionId)
                        updates.update(snapshot).forEach { progress(it) }
                    }
                    if (snapshot.phase == ExecutionPhase.Lost) "The Agent could not finish the request."
                    else harness.store.entries(agentId, sessionId).drop(before)
                        .filterIsInstance<SessionEntry.AssistantMessage>().lastOrNull()?.text ?: "The Agent finished without a reply."
                }
            } catch (e: TimeoutCancellationException) { return@ask "The Agent took too long to reply." }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { return@ask "The Agent could not finish the request." }
        }
        runs.join(sessionId)
        var reply = "The Agent finished without a reply."
        var failure: String? = null
        val updates = NativeVoiceProgress()
        throwing<ServerError, SendResult> {
            dispatch.send(SendParams(agentId = agentId, sessionId = sessionId, text = task, voice = true), null) {
                updates.update(it).forEach { update -> progress(update) }
                when (it) {
                    is AgentEvent.TextMessageEnd -> reply = it.text
                    is AgentEvent.RunError -> failure = "The Agent could not finish the request"
                    else -> Unit
                }
            }
        }
        runs.join(sessionId)
        failure?.let { error(it) }
        reply
    }

    private companion object {
        const val MAX_SDP_CHARS = 64_000
        const val START_TIMEOUT_MILLIS = 20_000L
        const val END_TIMEOUT_MILLIS = 5_000L
    }
}
