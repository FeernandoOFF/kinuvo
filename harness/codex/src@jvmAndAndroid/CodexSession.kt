package kinuvo.harness.codex

import kinuvo.harness.ExecutionAcceptance
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionRejected
import kinuvo.harness.ExecutionSession
import kinuvo.harness.HarnessEvent
import kinuvo.harness.RunKind
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.harness.messageText
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.surface.modelText
import kotlinx.coroutines.CancellationException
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.concurrent.Volatile

internal val CodexClient = CodexClientInfo("kinuvo", "0")

/** Never asks for a tool without Kinuvo's say: every approval is refused (see [CodexRequests]) and reads outside the read-only sandbox cannot run. */
private const val APPROVAL_POLICY = "untrusted"
private const val SANDBOX = "read-only"
private const val SANDBOX_TYPE = "readOnly"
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
    private val startProcess: suspend (CoroutineScope) -> CodexProcess,
) : ExecutionSession {
    override val capabilities = ExecutionCapabilities(resume = true, cancel = true)

    private class Turn(val scope: CoroutineScope) {
        @Volatile var process: CodexProcess? = null
        @Volatile var connection: CodexConnection? = null
        @Volatile var threadId: String? = null
        @Volatile var closed = false
    }

    private val reducer = CodexReducer(binding.state.generation).also { reducer -> previous?.let(reducer::thread) }
    private val lane = CodexLane(binding, onFailure = { e -> own.launch { lose("Event delivery failed: ${e.message}") } })
    private val requests = CodexRequests(::denied)
    private val gate = Mutex()
    private val submits = Mutex()
    @Volatile private var activeRun: RunId? = null
    private var current: Turn? = null

    fun start() {
        lane.start(binding.scope)
    }

    override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
        val run = input.runId ?: throw ExecutionRejected("A run id is required")
        val text = prompt(input)
        return submits.withLock {
            val turn = Turn(own + SupervisorJob(own.coroutineContext[Job]))
            gate.withLock {
                if (reducer.isLost) throw ExecutionRejected("The Codex connection was lost")
                if (reducer.busy) throw ExecutionRejected("The harness is already running a turn")
                activeRun = run
                current = turn
                perform(reducer.reserve(run))
            }
            val threadId = try {
                currentCoroutineContext().ensureActive()
                prepare(turn, input.instructions)
            } catch (e: Throwable) {
                withContext(NonCancellable) { release(turn); gate.withLock { perform(reducer.abandoned()) } }
                if (e is CancellationException) throw e
                throw ExecutionRejected(refusal(e), e)
            }
            val go = gate.withLock { (reducer.stopping == null).also { if (it) reducer.requested() } }
            if (!go) {
                withContext(NonCancellable) { release(turn); gate.withLock { perform(reducer.abandoned()) } }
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
                gate.withLock { perform(reducer.accepted(response.turn.id)) }
                own.launch { collect(turn) }
            }
            ExecutionAcceptance()
        }
    }

    /** Starts the turn's process and opens its thread, returning the thread id once it is stored as the Session's external id. */
    private suspend fun prepare(turn: Turn, instructions: String?): String {
        val process = startProcess(turn.scope)
        turn.process = process
        if (turn.closed) { process.close(); throw CancellationException("The Codex session was closed") }
        val connection = CodexConnection(process, requests, turn.scope, requestTimeoutMillis)
        turn.connection = connection
        if (turn.closed) { connection.close(); throw CancellationException("The Codex session was closed") }
        val version = connection.initialize(CodexClient).version
        if (version?.supported != true) throw CodexRefused("Codex ${version ?: "(unknown version)"} is not a supported version")
        if (connection.readAccount().needsSignIn) throw CodexRefused("Codex is not signed in")
        val known = gate.withLock { reducer.threadId }
        val response = if (known == null) connection.startThread(ThreadStartParams(
            model = model, cwd = cwd, approvalPolicy = JsonPrimitive(APPROVAL_POLICY), approvalsReviewer = "user", sandbox = SANDBOX,
            developerInstructions = instructions, config = LockedConfig, ephemeral = false, allowProviderModelFallback = false,
        )) else connection.resumeThread(ThreadResumeParams(
            threadId = known, model = model, cwd = cwd, approvalPolicy = JsonPrimitive(APPROVAL_POLICY), approvalsReviewer = "user", sandbox = SANDBOX,
            developerInstructions = instructions, config = LockedConfig,
        ))
        verify(response, known)
        if (known == null) {
            binding.state.reference(response.thread.id)
            gate.withLock { reducer.thread(response.thread.id) }
        }
        turn.threadId = response.thread.id
        return response.thread.id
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
        val watched = gate.withLock {
            val first = reducer.stopping == null
            perform(reducer.stop())
            reducer.stopping.takeIf { first }
        }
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
            own.cancel()
            lane.close()
            try { turn?.let { discard(it) } } finally { runCatching { binding.broker.lost() } }
        }
    }

    override suspend fun respond(requestId: InteractionId, answer: InteractionAnswer): Boolean = false

    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {
        error("Request is no longer pending")
    }

    private fun prompt(input: ExecutionInput): String {
        if (input.kind !is RunKind.Chat) throw ExecutionRejected("Codex runs chat turns only")
        if (input.attachments.isNotEmpty()) throw ExecutionRejected("Codex does not take attachments yet")
        if (input.options.isNotEmpty()) throw ExecutionRejected("Codex has no options to set")
        val text = messageText(input.action?.modelText(input.text) ?: input.text, input.inputs)
        if (text.isBlank()) throw ExecutionRejected("Prompt is empty")
        return text
    }

    private fun denied(itemId: String) {
        val run = activeRun ?: return
        val notice = SessionEntry.Notice("harness-call-denied:${run.value}:$itemId", "harness_call_denied", "Refused a tool call: Codex tools are not available yet.")
        if (!lane.enqueue(listOf(CodexEffect.Emit(HarnessEvent.Commit(run, listOf(notice), written = false))))) overflow()
    }

    /** Closes the turn's process before anything reports the turn's end, so the next turn never meets it. */
    private suspend fun discard(turn: Turn) {
        turn.closed = true
        withContext(NonCancellable) {
            try { turn.connection?.close() } finally {
                turn.process?.close()
                turn.scope.cancel()
            }
        }
    }

    private suspend fun release(turn: Turn) {
        discard(turn)
        gate.withLock { if (current === turn) current = null }
    }

    private suspend fun perform(produced: List<CodexEffect>) {
        if (produced.isEmpty()) return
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

private val LockedConfig = buildJsonObject {
    put("web_search", "disabled")
    put("agents.enabled", false)
}
