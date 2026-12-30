package kinuvo.harness.codex

import kinuvo.harness.ExecutionAcceptance
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.ExecutionSession
import kinuvo.harness.HarnessEvent
import kinuvo.harness.StallWatch
import kinuvo.harness.unreachedCallsNotice
import kinuvo.harness.McpServerDescriptor
import kinuvo.harness.RunKind
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.harness.messageText
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.surface.modelText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.concurrent.Volatile

internal val CodexClient = CodexClientInfo("kinuvo", "0")

/**
 * The Policy is the gate, not Codex's sandbox: an allowed command may run unsandboxed, as with ACP. Under `untrusted` Codex still asks before
 * running anything it does not know is safe, and [CodexRequests] accepts that only for the exact action its hook allowed.
 */
private const val APPROVAL_POLICY = "untrusted"
private const val SANDBOX = "danger-full-access"
private const val SANDBOX_TYPE = "dangerFullAccess"
private const val MAX_REASON_CHARS = 200

/** A compatibility check of the process or thread Codex reported failed; the turn is refused. */
internal class CodexRefused(message: String) : Exception(message)

/**
 * One Session's Codex generation. Each turn runs in a fresh `codex app-server` process on the Session's private Codex home and resumes the stored
 * thread, so a turn's process is gone before its terminal is reported; the exit of a turn's process is expected, not a loss.
 */
internal class CodexSession(
    private val binding: SessionBinding,
    private val own: CoroutineScope,
    previous: String?,
    private val cwd: String,
    private val model: String?,
    private val stopTimeoutMillis: Long,
    private val requestTimeoutMillis: Long,
    private val preflightTimeoutMillis: Long,
    private val io: CoroutineDispatcher,
    private val host: CodexTurnHost,
    private val requests: CodexRequests,
    stallMillis: Long,
) : ExecutionSession {
    override val capabilities = ExecutionCapabilities(resume = true, cancel = true, approvals = true)
    override val acceptsMcp = true

    private enum class Go { Send, Stopped, Lost }

    private class Turn(val scope: CoroutineScope, val run: CodexRun) {
        @Volatile var process: CodexProcess? = null
        @Volatile var endpoint: CodexHookEndpoint? = null
        @Volatile var proxy: CodexMcpProxy? = null
        @Volatile var connection: CodexConnection? = null
        @Volatile var threadId: String? = null
        @Volatile var closed = false
    }

    private val reducer = CodexReducer(binding.state.generation).also { reducer -> previous?.let(reducer::thread) }
    private val lane = CodexLane(binding, onFailure = { e -> own.launch { lose("Event delivery failed: ${e.message}") } })
    private val gate = Mutex()
    private val activity = StallWatch(stallMillis)
    private val submits = Mutex()
    private var current: Turn? = null
    private var delegatedCalls = 0
    private var startedBaseline = 0

    fun start() {
        requests.onDelegated = { gate.withLock { delegatedCalls++ } }
        requests.notify = { run, id, reason -> gate.withLock { perform(reducer.denied(run, id, reason)) } }
        requests.onExhausted = { own.launch { lose("Tool call ids were exhausted") } }
        lane.start(binding.scope)
        own.launch { activity.watch(::excused, ::stopStalled) }
    }

    private suspend fun excused() = gate.withLock { !reducer.busy || reducer.stopping != null || reducer.preparing || reducer.usingTool } || binding.state.snapshot().pending.isNotEmpty()

    /** Ends a turn that went quiet, as a Stop would, after saying why. */
    private suspend fun stopStalled() {
        gate.withLock { perform(reducer.stalled("Codex showed nothing for ${activity.limit}, so the turn was stopped. Send a message to continue.")) }
        cancel()
    }

    override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
        val run = input.runId ?: throw ExecutionRejected("A run id is required")
        val text = prompt(input)
        return submits.withLock {
            val turn = Turn(own + SupervisorJob(own.coroutineContext[Job]), CodexRun(run, input.kind))
            gate.withLock {
                if (reducer.isLost) throw ExecutionRejected("The Codex connection was lost")
                if (reducer.busy) throw ExecutionRejected("The harness is already running a turn")
                current = turn
                requests.begin(turn.run)
                delegatedCalls = 0
                startedBaseline = binding.state.delegatedToolCount()
                perform(reducer.reserve(run))
            }
            val threadId = try {
                currentCoroutineContext().ensureActive()
                prepare(turn, input.instructions, input.mcp?.takeIf { it.toolNames.isNotEmpty() })
            } catch (e: Throwable) {
                val stopped = withContext(NonCancellable) { release(turn); gate.withLock { (reducer.stopping != null).also { perform(reducer.abandoned()) } } }
                if (e is CancellationException) throw e
                if (stopped) return@withLock ExecutionAcceptance()
                throw ExecutionRejected(refusal(e), e)
            }
            val go = gate.withLock {
                when {
                    reducer.isLost -> Go.Lost
                    reducer.stopping != null -> Go.Stopped
                    else -> Go.Send.also { reducer.requested() }
                }
            }
            if (go != Go.Send) {
                withContext(NonCancellable) { release(turn); gate.withLock { perform(reducer.abandoned()) } }
                if (go == Go.Lost) throw ExecutionRejected("The Codex connection was lost")
                return@withLock ExecutionAcceptance()
            }
            withContext(NonCancellable) {
                val response = try {
                    checkNotNull(turn.connection).startTurn(TurnStartParams(threadId, listOf(CodexUserInput.text(text)), model = model))
                } catch (e: CodexRpcError) {
                    release(turn)
                    gate.withLock { perform(reducer.abandoned(refused = true)) }
                    throw ExecutionRejected("Codex refused the turn: ${redactSecrets(e.message.orEmpty()).take(MAX_REASON_CHARS)}", e)
                } catch (e: Exception) {
                    lose("Starting the turn failed: ${redactSecrets(e.message.orEmpty()).take(MAX_REASON_CHARS)}")
                    throw IllegalStateException("The turn may have reached Codex; its connection was lost", e)
                }
                turn.run.bindTurn(response.turn.id)
                gate.withLock { perform(reducer.accepted(response.turn.id)) }
                activity.beat()
                own.launch { collect(turn) }
            }
            ExecutionAcceptance()
        }
    }

    /** Starts the turn's process and opens its thread, returning the thread id once it is stored as the Session's external id. */
    private suspend fun prepare(turn: Turn, instructions: String?, mcp: McpServerDescriptor?): String {
        val webSearch = requests.webSearchAllowed(turn.run.kind)
        gate.withLock { reducer.webSearch(webSearch) }
        val proxy = mcp?.let { CodexMcpProxy.open(turn.scope, io, it) { !turn.closed && requests.isActive(turn.run) } }
        turn.proxy = proxy
        if (turn.closed) { proxy?.close(); throw CodexRefused("The Codex session was closed") }
        var expectation = host.expectation(webSearch, proxy?.let { CodexMcpConfig(it.url, checkNotNull(mcp).toolNames) })
        val endpoint = CodexHookEndpoint.open(turn.scope, io, requests::hook)
        turn.endpoint = endpoint
        if (turn.closed) { endpoint.close(); throw CodexRefused("The Codex session was closed") }
        val process = host.start(turn.scope, expectation, endpoint, proxy?.capability)
        turn.process = process
        if (turn.closed) { process.close(); throw CodexRefused("The Codex session was closed") }
        val connection = CodexConnection(process, requests, turn.scope, requestTimeoutMillis)
        turn.connection = connection
        if (turn.closed) { connection.close(); throw CodexRefused("The Codex session was closed") }
        val version = connection.initialize(CodexClient).version
        if (version?.supported != true) throw CodexRefused("Codex ${version ?: "(unknown version)"} is not supported. Use ${CodexVersion.SupportedRange}")
        if (connection.readAccount().needsSignIn) throw CodexRefused("Codex is not signed in")
        val launches = admitWorkspaceLaunches(turn.run, connection, expectation)
        expectation = preflight(connection, expectation, enroll = true, launches = launches)
        val locked = lockedConfig(webSearch)
        val known = gate.withLock { reducer.threadId }
        val response = if (known == null) connection.startThread(ThreadStartParams(
            model = model, cwd = cwd, approvalPolicy = JsonPrimitive(APPROVAL_POLICY), approvalsReviewer = "user", sandbox = SANDBOX,
            developerInstructions = instructions, config = locked, ephemeral = false, allowProviderModelFallback = false,
        )) else connection.resumeThread(ThreadResumeParams(
            threadId = known, model = model, cwd = cwd, approvalPolicy = JsonPrimitive(APPROVAL_POLICY), approvalsReviewer = "user", sandbox = SANDBOX,
            developerInstructions = instructions, config = locked,
        ))
        verify(response, known)
        val verified = preflight(connection, expectation, enroll = false, threadId = response.thread.id, launches = launches)
        turn.run.mcpTools = mcp?.toolNames
        turn.run.workspaceMcp = verified.workspaceMcp
        gate.withLock { perform(reducer.mcp(mcp?.toolNames.orEmpty(), verified.workspaceMcp)) }
        if (known == null) {
            binding.state.reference(response.thread.id)
            gate.withLock { reducer.thread(response.thread.id) }
        }
        turn.threadId = response.thread.id
        turn.run.bindThread(response.thread.id)
        return response.thread.id
    }

    /**
     * Codex starts every stdio MCP server a workspace config defines at `thread/start`, so each launch is decided by the Policy first, as a native Execute,
     * and a refusal ends the turn before any thread exists. The wait for an Ask is outside the preflight's deadline.
     */
    private suspend fun admitWorkspaceLaunches(run: CodexRun, connection: CodexConnection, expectation: CodexExpectation): List<McpLaunch> {
        val launches = try {
            withTimeoutOrNull(preflightTimeoutMillis) {
                val config = connection.readConfig(cwd, preflightTimeoutMillis)
                settingsRefusal(config, connection.readConfigRequirements(preflightTimeoutMillis), expectation)?.let { throw CodexRefused(it) }
                workspaceMcpLaunches(config, expectation)
            }
        } catch (e: CodexTimeoutException) { null } ?: throw CodexRefused("Codex did not report its settings in time")
        launches.forEachIndexed { index, launch -> requests.mcpLaunch(run, index, launch)?.let { throw CodexRefused(it) } }
        return launches
    }

    /**
     * Refuses the turn when this Codex's settings, hooks or MCP servers would let a tool run outside the Policy, or its MCP launches are no longer the
     * [launches] the Policy decided, and returns what it verified, workspace MCP servers included; [enroll] trusts Kinuvo's own hook once.
     */
    private suspend fun preflight(connection: CodexConnection, expectation: CodexExpectation, enroll: Boolean, launches: List<McpLaunch>, threadId: String? = null): CodexExpectation =
        try { withTimeoutOrNull(preflightTimeoutMillis) { check(connection, expectation, enroll, launches, threadId) } } catch (e: CodexTimeoutException) { null }
            ?: throw CodexRefused("Codex did not report its settings in time")

    private suspend fun check(connection: CodexConnection, expectation: CodexExpectation, enroll: Boolean, launches: List<McpLaunch>, threadId: String?): CodexExpectation {
        val limit = preflightTimeoutMillis
        val config = connection.readConfig(cwd, limit)
        settingsRefusal(config, connection.readConfigRequirements(limit), expectation)?.let { throw CodexRefused(it) }
        if (workspaceMcpLaunches(config, expectation) != launches) throw CodexRefused("Codex's MCP server settings changed while their launch was decided")
        val servers = connection.listMcpServers(threadId, limit)
        val workspace = workspaceMcpServers(config, expectation).associateWith { name -> servers.firstOrNull { it.name == name }?.tools?.keys.orEmpty() }
        val scoped = expectation.copy(workspaceMcp = workspace)
        mcpRefusal(servers, scoped, exact = threadId != null)?.let { throw CodexRefused(it) }
        val (check, refusal) = hookCheck(connection.listHooks(listOf(cwd), limit), cwd, scoped)
        refusal?.let { throw CodexRefused(it) }
        if (check !is HookCheck.NeedsTrust) return scoped
        if (!enroll) throw CodexRefused("Kinuvo's hook is not trusted")
        val enrolled = scoped.copy(profile = host.trust(check.key, check.hash))
        val (confirmed, refused) = hookCheck(connection.listHooks(listOf(cwd), limit), cwd, enrolled)
        refused?.let { throw CodexRefused(it) }
        if (confirmed != HookCheck.Trusted) throw CodexRefused("Codex did not trust Kinuvo's hook")
        return enrolled
    }

    private fun verify(response: ThreadResponse, expected: String?) {
        if (expected != null && response.thread.id != expected) throw CodexRefused("Codex resumed another thread")
        if (response.thread.ephemeral) throw CodexRefused("Codex returned an ephemeral thread")
        if (model != null && response.model != model) throw CodexRefused("Codex is running another model")
        val sandbox = ((response.sandbox as? JsonObject)?.get("type") as? JsonPrimitive)?.contentOrNull
        if ((response.approvalPolicy as? JsonPrimitive)?.contentOrNull != APPROVAL_POLICY || sandbox != SANDBOX_TYPE) throw CodexRefused("Codex did not apply the locked profile")
    }

    private fun refusal(e: Throwable): String = when (e) {
        is CodexRefused -> e.message.orEmpty()
        is IOException -> "Codex could not be started"
        is CodexLostException, is CodexTimeoutException -> "Codex stopped answering while the turn was prepared"
        else -> "The turn could not be prepared: ${redactSecrets(e.message.orEmpty()).take(MAX_REASON_CHARS)}"
    }

    override suspend fun cancel() {
        val (watched, preparing) = gate.withLock {
            val first = reducer.stopping == null
            requests.cancel()
            perform(reducer.stop())
            reducer.stopping.takeIf { first } to current.takeIf { reducer.preparing }
        }
        preparing?.let { turn -> own.launch(start = CoroutineStart.ATOMIC) { discard(turn) } }
        watched?.let { run ->
            own.launch {
                delay(stopTimeoutMillis)
                gate.withLock { perform(reducer.stopExpired(run)) }
            }
        }
    }

    override suspend fun close() {
        withContext(NonCancellable) {
            val turn = gate.withLock { reducer.close(); current }
            requests.close()
            own.cancel()
            lane.close()
            try { turn?.let { discard(it) } } finally { runCatching { binding.broker.lost() } }
        }
    }

    override suspend fun respond(requestId: InteractionId, answer: InteractionAnswer): Boolean = requests.answer(requestId, answer).also { activity.beat() }

    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {
        check(respond(requestId, answer)) { "Request is no longer pending" }
    }

    private fun prompt(input: ExecutionInput): String {
        if (input.kind !is RunKind.Chat) throw ExecutionRejected("Codex runs chat turns only")
        if (input.attachments.isNotEmpty()) throw ExecutionRejected("Codex does not take attachments yet")
        if (input.options.isNotEmpty()) throw ExecutionRejected("Codex has no options to set")
        val text = messageText(input.action?.modelText(input.text) ?: input.text, input.inputs)
        if (text.isBlank()) throw ExecutionRejected("Prompt is empty")
        return text
    }

    /** Closes the turn's process before anything reports the turn's end, so the next turn never meets it. */
    private suspend fun discard(turn: Turn) {
        turn.closed = true
        withContext(NonCancellable) {
            try { turn.connection?.close() } finally {
                try { turn.process?.close() } finally {
                    turn.proxy?.close()
                    turn.endpoint?.close()
                    turn.scope.cancel()
                }
            }
        }
    }

    private suspend fun release(turn: Turn) {
        discard(turn)
        gate.withLock { if (current === turn) current = null }
    }

    /** A delegated call's Codex item is dropped, so one that never reached the Server's endpoint (credential revoked, transport error) is reported when the turn ends. */
    private suspend fun withUnreachedCalls(effects: List<CodexEffect>): List<CodexEffect> {
        val index = effects.indexOfFirst { (it as? CodexEffect.Emit)?.event is HarnessEvent.TurnTerminal }
        if (index < 0) return effects
        val terminal = (effects[index] as CodexEffect.Emit).event as HarnessEvent.TurnTerminal
        val missing = delegatedCalls - (binding.state.delegatedToolCount() - startedBaseline)
        delegatedCalls = 0
        val notice = unreachedCallsNotice(terminal, missing) ?: return effects
        return effects.take(index) + CodexEffect.Emit(HarnessEvent.Commit(terminal.runId, listOf(notice), written = false)) + effects.drop(index)
    }

    private suspend fun perform(emitted: List<CodexEffect>) {
        if (emitted.isEmpty()) return
        val produced = withUnreachedCalls(emitted)
        for (effect in produced) when (val event = (effect as? CodexEffect.Emit)?.event) {
            is HarnessEvent.TurnTerminal -> requests.end(event.runId)
            is HarnessEvent.Lost -> requests.close()
            else -> Unit
        }
        if (!lane.enqueue(produced)) return overflow()
        for (effect in produced) when (effect) {
            is CodexEffect.Interrupt -> current?.let { turn ->
                own.launch {
                    try { turn.connection?.interruptTurn(turn.threadId.orEmpty(), effect.turnId) } catch (e: CancellationException) { throw e } catch (e: Exception) { /* the stop deadline decides */ }
                }
            }
            CodexEffect.Kill -> current?.let { turn -> own.launch(start = CoroutineStart.ATOMIC) { discard(turn) } }
            else -> Unit
        }
    }

    private fun overflow() {
        own.launch(start = CoroutineStart.ATOMIC) {
            val turn = gate.withLock { reducer.close(); current }
            requests.close()
            turn?.let { discard(it) }
            lane.abort("The event buffer overflowed")
        }
    }

    private suspend fun lose(reason: String) = gate.withLock { perform(reducer.lost(reason)) }

    /** Reduces the turn's notifications until its process ends: by the turn's own end, which the session closes the process for, or by a loss. */
    private suspend fun collect(turn: Turn) {
        val connection = checkNotNull(turn.connection)
        var ended = false
        try {
            connection.notifications.collect { notification ->
                activity.beat()
                if (notification is CodexNotification.TurnCompleted) discard(turn)
                gate.withLock {
                    perform(reducer.receive(notification))
                    if (!reducer.busy) ended = true
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return lose("Handling Codex output failed: ${e.message}")
        } finally {
            if (ended) gate.withLock { if (current === turn) current = null }
        }
        if (!ended) lose(connection.lost.await().detail)
    }
}

private fun lockedConfig(webSearch: Boolean) = buildJsonObject {
    put("web_search", if (webSearch) "live" else "disabled")
    put("agents.enabled", false)
}
