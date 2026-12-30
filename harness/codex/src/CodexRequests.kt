package kinuvo.harness.codex

import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessVerdict
import kinuvo.harness.RunKind
import kinuvo.harness.SessionBinding
import kinuvo.harness.toHarnessJson
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExternalApprovalOption
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val DENIED = "Tool calls are not available in this session"
private const val MCP_REFUSED = "MCP tools are not available"
private const val MCP_PREFIX = "mcp__"
private const val ALLOW_ONCE = "allow-once"
private const val DENY = "deny"
private const val MAX_USED_IDS = 10_000
private const val MAX_REASON = 200

/** The name Codex 0.178 gives a tool to the model and its hook: anything but ASCII letters, digits and `_` becomes `_`. A name it hashes or shortens is not recognised, so that call is refused; two allowed tools that map to the same name both match it, and the Server decides on the raw name. */
internal fun callableName(tool: String) = tool.map { if (it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '_') it else '_' }.joinToString("").ifEmpty { "_" }

/** The run whose tool calls are decided; compared by identity, so a call decided for an earlier run never applies to a later one. */
internal class CodexRun(val runId: RunId, val kind: RunKind) {
    /** The tools of the Kinuvo MCP server Codex was verified to run for this turn; its calls are delegated only once this is set, and only for these. */
    @Volatile var mcpTools: Set<String>? = null

    /** The workspace MCP servers Codex was verified to run for this turn, with their listed tools; their calls are decided by the Policy. */
    @Volatile var workspaceMcp: Map<String, Set<String>> = emptyMap()
    private val thread = CompletableDeferred<String>()
    private val turn = CompletableDeferred<String>()

    fun bindThread(id: String) { thread.complete(id) }
    fun bindTurn(id: String) { turn.complete(id) }
    fun revoke() {
        thread.cancel()
        turn.cancel()
    }

    suspend fun thread() = thread.await()
    suspend fun turn() = turn.await()
}

/** A hook's answer in the helper's wire form: [body] is the hook's stdout when [allowed], else the reason the call is blocked. */
internal class CodexHookResult(val allowed: Boolean, val body: String)

/**
 * Decides one Session's Codex tool calls. The synchronous `PreToolUse` hook is the authority (policy verdict Allow, Deny or Ask); an exec or file
 * approval request from Codex is accepted once only for the exact action an allowed hook call recorded. Everything fails closed: an unknown,
 * foreign, malformed or replayed call, a policy failure, a cancelled or timed-out ask, a stopped or ended run and a closed generation all deny.
 */
internal class CodexRequests(
    private val registration: AgentRegistration,
    private val binding: SessionBinding,
    private val policy: HarnessPolicy,
) : CodexRequestHandler {
    private enum class Stage { Deciding, Allowed, Done }

    private class Call(val id: String, val name: String, val input: JsonObject, val command: String?, val paths: List<String>, val parent: String?, var stage: Stage = Stage.Deciding) {
        val approvals = mutableSetOf<String>()
    }

    private val lock = Mutex()
    @Volatile private var active: CodexRun? = null
    @Volatile private var closed = false
    private val calls = mutableMapOf<String, Call>()
    private val used = mutableSetOf<String>()
    private val asking = mutableSetOf<Job>()

    /** Told of a refused call, to show the owner; set by the session that owns the lane. */
    var notify: suspend (RunId, id: String, reason: String) -> Unit = { _, _, _ -> }

    /** Told, before the hook is answered, of a call verified as delegated to the run's Kinuvo MCP server. */
    var onDelegated: suspend (String) -> Unit = {}

    /** Told when the tool use ids ran out, so the generation is lost rather than denying every call. */
    var onExhausted: () -> Unit = {}

    suspend fun begin(run: CodexRun) {
        val (jobs, before) = lock.withLock {
            if (closed) return
            (revoke() to active).also { active = run }
        }
        before?.revoke()
        jobs.forEach { it.cancel() }
    }

    /** Revokes the run's calls and cancels its asks. */
    suspend fun end(runId: RunId) {
        val (jobs, run) = lock.withLock { if (active?.runId == runId) revoke() to active.also { active = null } else emptyList<Job>() to null }
        run?.revoke()
        jobs.forEach { it.cancel() }
    }

    suspend fun cancel() {
        val (jobs, run) = lock.withLock { revoke() to active.also { active = null } }
        run?.revoke()
        jobs.forEach { it.cancel() }
    }

    suspend fun close() {
        val (jobs, run) = lock.withLock { closed = true; revoke() to active.also { active = null } }
        run?.revoke()
        jobs.forEach { it.cancel() }
    }

    /** Whether [run] is the run whose tool calls are decided, for the credential proxy's check on every request. */
    fun isActive(run: CodexRun) = active === run && !closed

    /** Hosted web search has no per-call gate, so it runs only in a turn whose Policy allows Network without asking. */
    suspend fun webSearchAllowed(kind: RunKind): Boolean = try {
        policy.decide(registration, binding.state.sessionId, kind, webSearchCall()) == HarnessVerdict.Allow
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    suspend fun answer(id: InteractionId, answer: InteractionAnswer): Boolean = binding.broker.answer(id, answer.toHarnessJson())

    private fun revoke(): List<Job> {
        calls.values.forEach { it.stage = Stage.Done }
        calls.clear()
        return asking.toList().also { asking.clear() }
    }

    /** The hook's decision for [raw], the hook's stdin; never throws except to cancel. */
    suspend fun hook(raw: String): CodexHookResult {
        val input = try {
            CodexJson.parseToJsonElement(raw) as? JsonObject
        } catch (e: SerializationException) {
            null
        } ?: return block("The hook input is malformed")
        val id = input.text("tool_use_id")
        val name = input.text("tool_name")
        val arguments = input["tool_input"] as? JsonObject
        val parent = input.text("parent_tool_use_id")
        if (input.text("hook_event_name") != "PreToolUse" || id == null || name == null || arguments == null) return block("The hook input is malformed")
        if (input["agent_id"].let { it != null && it != JsonNull }) return block(DENIED)
        val run = lock.withLock { active?.takeIf { !closed } } ?: return block(DENIED)
        val thread = input.text("session_id")
        val turn = input.text("turn_id")
        if (thread == null || turn == null) return block("The hook input is malformed")
        val bound = try {
            run.thread() == thread && run.turn() == turn
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            false
        }
        if (!bound) return block(DENIED)
        if (name.startsWith(KINUVO_PREFIX)) return delegateKinuvoMcp(run, id, name, arguments)
        val call = try {
            if (name.startsWith(MCP_PREFIX)) mcpCall(run.workspaceMcp, name, arguments) else nativeCall(name, arguments)
        } catch (e: CodexToolRefused) {
            return refuse(run, id, e.message ?: DENIED, admit(run, id, name, arguments, null, parent))
        }
        val record = admit(run, id, name, arguments, call, parent)
        if (record == null) return refuse(run, id, DENIED, null)
        try {
            return decide(run, record, call)
        } catch (e: CancellationException) {
            lock.withLock { record.stage = Stage.Done }
            throw e
        }
    }

    /** A Kinuvo MCP call is decided by the Server's own tool gate behind the proxy, so the hook only checks it is a call of this run's acknowledged tool. */
    private suspend fun delegateKinuvoMcp(run: CodexRun, id: String, name: String, arguments: JsonObject): CodexHookResult {
        val record = admit(run, id, name, arguments, null) ?: return refuse(run, id, DENIED, null)
        if (run.mcpTools?.let { tools -> name.startsWith(KINUVO_PREFIX) && tools.any { callableName(it) == name.removePrefix(KINUVO_PREFIX) } } != true) return refuse(run, id, MCP_REFUSED, record)
        return allow(run, record).also { if (it.allowed) onDelegated(id) }
    }

    private suspend fun admit(run: CodexRun, id: String, name: String, arguments: JsonObject, call: CodexCall?, parent: String? = null): Call? = lock.withLock {
        if (active !== run || closed) return@withLock null
        if (used.size >= MAX_USED_IDS) {
            onExhausted()
            return@withLock null
        }
        if (!used.add(id)) {
            calls.remove(id)?.stage = Stage.Done
            return@withLock null
        }
        Call(id, name, arguments, call?.command, call?.paths.orEmpty(), parent).also { calls[id] = it }
    }

    /**
     * Decides a workspace stdio MCP server's own process as a native Execute, before Codex starts it: Allow and an approved Ask return null, anything else
     * the reason, which names the server and is also shown as a Notice.
     */
    suspend fun mcpLaunch(run: CodexRun, index: Int, launch: McpLaunch): String? {
        val call = launchCall(launch)
        val id = "mcp-launch-${run.runId.value}-$index"
        val record = admit(run, id, call.name, JsonObject(emptyMap()), call) ?: return DENIED
        val result = try {
            decide(run, record, call, "MCP server '${shown(launch.server, 40)}' will not start: ")
        } finally {
            withContext(NonCancellable) { lock.withLock { record.stage = Stage.Done; calls.remove(id) } }
        }
        return if (result.allowed) null else result.body
    }

    private suspend fun decide(run: CodexRun, record: Call, call: CodexCall, prefix: String = ""): CodexHookResult {
        val verdict = try {
            policy.decide(registration, binding.state.sessionId, run.kind, call.call)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HarnessVerdict.Deny("The policy could not decide")
        }
        val decided = lock.withLock { if (active === run && record.stage == Stage.Deciding) verdict else null }
            ?: return refuse(run, record.id, prefix + DENIED, record)
        return when (decided) {
            HarnessVerdict.Allow -> allow(run, record)
            HarnessVerdict.Ask -> when (withTimeoutOrNull(APPROVAL_WAIT_MILLIS) { ask(run, record, call) }) {
                true -> allow(run, record)
                false -> refuse(run, record.id, prefix + "Not approved", record)
                null -> refuse(run, record.id, prefix + "The Approval had no answer for 10 minutes, so it did not run", record)
            }
            is HarnessVerdict.Deny -> refuse(run, record.id, prefix + decided.reason, record)
        }
    }

    private suspend fun allow(run: CodexRun, record: Call): CodexHookResult {
        val allowed = lock.withLock { (active === run && !closed && record.stage == Stage.Deciding).also { if (it) record.stage = Stage.Allowed } }
        if (!allowed) return refuse(run, record.id, DENIED, record)
        return CodexHookResult(true, buildJsonObject {
            put("hookSpecificOutput", buildJsonObject {
                put("hookEventName", "PreToolUse")
                put("permissionDecision", "allow")
                put("updatedInput", record.input)
            })
        }.toString())
    }

    private suspend fun ask(run: CodexRun, record: Call, call: CodexCall): Boolean {
        val approval = PendingInteraction.HarnessApproval(
            InteractionId(record.id), record.name, describe(call),
            listOf(ExternalApprovalOption(ALLOW_ONCE, "Allow once", "allow_once"), ExternalApprovalOption(DENY, "Deny", "reject_once")),
            toolCallId = ToolCallId(record.id),
        )
        val answer = coroutineScope {
            val job = async(start = CoroutineStart.LAZY) { binding.broker.ask(approval, ::validate) }
            val registered = lock.withLock { (active === run && record.stage == Stage.Deciding).also { if (it) asking += job } }
            if (!registered) job.cancel() else job.start()
            try {
                job.await()
            } catch (e: CancellationException) {
                if (!currentCoroutineContext().isActive) throw e
                null
            } catch (e: IllegalStateException) {
                null
            } finally {
                withContext(NonCancellable) { lock.withLock { asking -= job } }
            }
        }
        return lock.withLock { answer.isAllowOnce() && !closed && active === run && record.stage == Stage.Deciding }
    }

    private suspend fun block(reason: String) = CodexHookResult(false, shown(reason, MAX_REASON))

    /** A refusal the owner sees as a Notice; [record] null means the call was never recorded, which is also refused. */
    private suspend fun refuse(run: CodexRun, id: String, reason: String, record: Call?): CodexHookResult {
        val text = shown(reason, MAX_REASON)
        val current = lock.withLock {
            record?.stage = Stage.Done
            active === run
        }
        if (current) notify(run.runId, id, text)
        return CodexHookResult(false, text)
    }

    override suspend fun commandApproval(request: CommandApprovalRequest): ApprovalDecision {
        val matched = approved(request.threadId, request.turnId, request.itemId, request.approvalId.orEmpty()) { call ->
            !call.isPatch() && request.kind in setOf(null, "command") && request.additionalPermissions.absent() && request.networkApprovalContext.absent() &&
                (request.command == null || matches(call.command, request.command))
        }
        val offered = request.availableDecisions?.mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }
        if (matched && (offered == null || ApprovalDecision.Accept.wire in offered)) return ApprovalDecision.Accept
        notifyUnmatched(request.itemId, "An unapproved command was refused")
        return if (offered == null || ApprovalDecision.Decline.wire in offered) ApprovalDecision.Decline else ApprovalDecision.Cancel
    }

    override suspend fun fileChangeApproval(request: FileChangeApprovalRequest): ApprovalDecision {
        if (request.grantRoot == null && approved(request.threadId, request.turnId, request.itemId, "") { it.isPatch() }) return ApprovalDecision.Accept
        notifyUnmatched(request.itemId, "An unapproved file change was refused")
        return ApprovalDecision.Decline
    }

    /**
     * Codex asks again before a workspace MCP call the hook already decided. That question is accepted once, for an allowed call of the same server and
     * tool (and arguments, when it names them); a server's own form is always declined.
     */
    override suspend fun mcpElicitation(request: McpElicitationRequest): Boolean {
        val tool = request.meta?.text("tool_name")
        val asksToRun = request.meta?.text("codex_approval_kind") == "mcp_tool_call" && request.mode == "form" &&
            (request.requestedSchema?.get("properties") as? JsonObject).orEmpty().isEmpty()
        val turn = request.turnId
        if (!asksToRun || tool == null || turn == null) return false
        val run = bound(request.threadId, turn) ?: return false
        if (run.workspaceMcp[request.serverName]?.contains(tool) != true) return false
        val name = mcpToolName(callableName(request.serverName), callableName(tool))
        val arguments = request.meta["tool_params"].takeUnless { it.absent() }
        return lock.withLock {
            active === run && calls.values.any { it.stage == Stage.Allowed && it.name == name && (arguments == null || it.input == arguments) && it.approvals.add("") }
        }
    }

    private fun Call.isPatch() = name == PATCH_TOOL

    private fun JsonElement?.absent() = this == null || this == JsonNull

    /** A patch applied from inside a shell command is approved under the shell call's item id, which its own hook names as `parent_tool_use_id`. */
    private suspend fun approved(thread: String, turn: String, itemId: String, approval: String, matches: (Call) -> Boolean): Boolean {
        val run = bound(thread, turn) ?: return false
        return lock.withLock {
            val parent = calls[itemId]
            val candidates = listOfNotNull(parent) + if (parent?.stage == Stage.Allowed) calls.values.filter { it.parent == itemId } else emptyList()
            active === run && candidates.any { it.stage == Stage.Allowed && matches(it) && it.approvals.add(approval) }
        }
    }

    private suspend fun bound(thread: String, turn: String): CodexRun? {
        val run = lock.withLock { active?.takeIf { !closed } } ?: return null
        return try {
            run.takeIf { it.thread() == thread && it.turn() == turn }
        } catch (e: CancellationException) {
            if (!currentCoroutineContext().isActive) throw e
            null
        }
    }

    private suspend fun notifyUnmatched(itemId: String, reason: String) {
        val run = lock.withLock { active?.takeIf { !closed } } ?: return
        notify(run.runId, itemId, reason)
    }

    private fun validate(answer: JsonElement) {
        require(answer == JsonNull || (answer is JsonObject && answer.keys == setOf("optionId") && answer.text("optionId") in setOf(ALLOW_ONCE, DENY))) { "Unknown Approval option" }
    }

    private fun JsonElement?.isAllowOnce() = this is JsonObject && text("optionId") == ALLOW_ONCE

    private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}

private val ShellWrapper = Regex("""^(?:\S*/)?(?:ba|z|da|)sh\s+-l?c\s+(.+)$""", RegexOption.DOT_MATCHES_ALL)

/** Whether Codex's [shown] command is the recorded [command], either as written or inside the `sh -c '…'` wrapper Codex adds. */
internal fun matches(command: String?, shown: String): Boolean {
    if (command == null) return false
    if (shown == command) return true
    val argument = ShellWrapper.matchEntire(shown.trim())?.groupValues?.get(1)?.trim() ?: return false
    val unquoted = when {
        argument.length >= 2 && argument.first() == '\'' && argument.last() == '\'' -> argument.substring(1, argument.length - 1).replace("'\\''", "'")
        argument.length >= 2 && argument.first() == '"' && argument.last() == '"' -> argument.substring(1, argument.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
        else -> argument
    }
    return unquoted == command
}
