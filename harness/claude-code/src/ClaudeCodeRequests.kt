package kinuvo.harness.claudecode

import kinuvo.harness.HarnessVerdict
import kinuvo.harness.McpServerDescriptor
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.RunKind
import kinuvo.harness.SessionBinding
import kinuvo.harness.toHarnessJson
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExternalApprovalOption
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.CancellationException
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
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile

internal const val POLICY_CALLBACK_ID = "kinuvo-policy"
internal const val SKILL_DENY_CALLBACK_ID = "kinuvo-skill-deny"

internal val PolicyHooks = mapOf(
    "PreToolUse" to listOf(HookMatcher(".*", listOf(POLICY_CALLBACK_ID), 30, HookFailure.Block)),
    "PreSkillShellCommand" to listOf(HookMatcher(null, listOf(SKILL_DENY_CALLBACK_ID), 30, HookFailure.Block)),
)

private const val DENIED = "Tool calls are not available in this session"
private const val ALLOW_ONCE = "allow-once"
private const val DENY = "deny"
private const val MAX_USED_IDS = 50_000
private const val MCP_PREFIX = "mcp__"
internal const val KINUVO_PREFIX = "mcp__kinuvo__"

/** The run whose tool calls are decided; compared by identity, so a call decided for an earlier run never applies to a later one. */
internal class ClaudeCodeRun(val runId: RunId, val kind: RunKind, val mcp: McpServerDescriptor? = null) {
    /** Set once the CLI confirmed it runs exactly [mcp]; Kinuvo MCP calls are delegated only after that. */
    @Volatile var mcpAcknowledged = false
}

/**
 * Decides the CLI's tool calls for one binding generation: the PreToolUse hook is the authority (policy verdict Allow, Deny or Ask), and a
 * `can_use_tool` request is honored only for a call the hook recorded, with the same id, name and input, and only by asking the owner once.
 * Everything fails closed: an unknown callback, tool or id, a policy failure, a stopped or ended run and a closed generation all deny.
 */
internal class ClaudeCodeRequests(
    private val registration: AgentRegistration,
    private val binding: SessionBinding,
    private val policy: HarnessPolicy,
) : ClaudeCodeRequestHandler {
    private enum class Stage { Deciding, Allowed, Asked, Asking, Done }

    private class Call(val name: String, val input: JsonObject, val provenance: ClaudeCodeMcpProvenance?, var stage: Stage = Stage.Deciding)

    private val lock = Mutex()
    private var active: ClaudeCodeRun? = null
    private var closed = false
    private var cliSession: String? = null
    private val calls = mutableMapOf<String, Call>()
    private val used = mutableSetOf<String>()
    private val asking = mutableSetOf<Job>()

    /** Told of a refused call, to show the owner; set by the session that owns the lane. */
    var notify: (RunId, SessionEntry.Notice) -> Unit = { _, _ -> }

    /** Told, before the hook is answered, of a call verified as delegated to the run's Kinuvo MCP server. */
    var onDelegated: suspend (String) -> Unit = {}

    /** Told when the generation's tool use ids ran out, so it is lost rather than denying every call. */
    var onExhausted: () -> Unit = {}

    suspend fun begin(run: ClaudeCodeRun) {
        val jobs = lock.withLock {
            if (closed) return
            revoke().also { active = run }
        }
        jobs.forEach { it.cancel() }
    }

    /** Revokes the run's calls and cancels its asks; the next [begin] makes the handler usable again. */
    suspend fun end(runId: RunId) {
        val jobs = lock.withLock { if (active?.runId == runId) revoke() else emptyList() }
        jobs.forEach { it.cancel() }
    }

    suspend fun cancel() {
        val jobs = lock.withLock { revoke() }
        jobs.forEach { it.cancel() }
    }

    suspend fun close() {
        val jobs = lock.withLock { closed = true; revoke() }
        jobs.forEach { it.cancel() }
    }

    suspend fun answer(id: InteractionId, answer: InteractionAnswer): Boolean = binding.broker.answer(id, answer.toHarnessJson())

    private fun revoke(): List<Job> {
        active = null
        calls.values.forEach { it.stage = Stage.Done }
        calls.clear()
        return asking.toList().also { asking.clear() }
    }

    override suspend fun hookCallback(request: IncomingRequest.HookCallback): JsonObject {
        when (request.callbackId) {
            SKILL_DENY_CALLBACK_ID -> return hookReply("PreSkillShellCommand", "deny", "Skills are not available in this session")
            POLICY_CALLBACK_ID -> Unit
            else -> throw IllegalArgumentException("Unknown callback '${request.callbackId}'")
        }
        val input = request.input
        require(input.string("hook_event_name") == "PreToolUse") { "Unexpected hook event" }
        val id = input.string("tool_use_id")?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Hook without a tool use id")
        require(request.toolUseId == null || request.toolUseId == id) { "Tool use ids differ" }
        val name = input.string("tool_name")?.takeIf { it.isNotBlank() } ?: throw IllegalArgumentException("Hook without a tool name")
        val arguments = input["tool_input"] as? JsonObject ?: throw IllegalArgumentException("Tool input is not an object")
        val provenance = input.mcpProvenance()
        val run = lock.withLock { admit(input, id, name, arguments, provenance) } ?: return hookReply("PreToolUse", "deny", DENIED)
        if (name.startsWith(MCP_PREFIX)) return delegateKinuvoMcp(run, id, name, provenance)
        val call = try {
            nativeCall(name, arguments)
        } catch (e: ClaudeCodeToolRefused) {
            return refuse(run, id, e.message ?: DENIED)
        }
        val verdict = try {
            policy.decide(registration, binding.state.sessionId, run.kind, call)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            HarnessVerdict.Deny("The policy could not decide")
        }
        val decided = lock.withLock {
            val record = calls[id]
            if (active !== run || record == null || record.stage != Stage.Deciding) return@withLock null
            record.stage = when (verdict) {
                HarnessVerdict.Allow -> Stage.Allowed
                HarnessVerdict.Ask -> Stage.Asked
                is HarnessVerdict.Deny -> Stage.Done
            }
            verdict
        } ?: return hookReply("PreToolUse", "deny", DENIED)
        return when (decided) {
            HarnessVerdict.Allow -> hookReply("PreToolUse", "allow")
            HarnessVerdict.Ask -> hookReply("PreToolUse", "ask")
            is HarnessVerdict.Deny -> refuse(run, id, decided.reason, record = false)
        }
    }

    /** A Kinuvo MCP call is decided by its own tool gate behind the endpoint, so the hook only checks it is that server's call for this run; anything else under `mcp__` is refused. */
    private suspend fun delegateKinuvoMcp(run: ClaudeCodeRun, id: String, name: String, provenance: ClaudeCodeMcpProvenance?): JsonObject {
        val descriptor = run.mcp
        val delegated = descriptor != null && run.mcpAcknowledged && name.startsWith(KINUVO_PREFIX) && name.removePrefix(KINUVO_PREFIX) in descriptor.toolNames &&
            provenance == ClaudeCodeMcpProvenance(KINUVO_MCP, "dynamic")
        if (!delegated) return refuse(run, id, "MCP tools are not available")
        val allowed = lock.withLock {
            val record = calls[id]
            (active === run && record != null && record.stage == Stage.Deciding).also { if (it) record!!.stage = Stage.Allowed }
        }
        if (allowed) onDelegated(id)
        return hookReply("PreToolUse", if (allowed) "allow" else "deny", if (allowed) null else DENIED)
    }

    private fun admit(input: JsonObject, id: String, name: String, arguments: JsonObject, provenance: ClaudeCodeMcpProvenance?): ClaudeCodeRun? {
        val run = active?.takeIf { !closed } ?: return null
        if (input["agent_id"] != null && input["agent_id"] != JsonNull) return null
        input.string("session_id")?.let { session ->
            if (cliSession == null) cliSession = session else if (cliSession != session) return null
        }
        if (used.size >= MAX_USED_IDS) {
            onExhausted()
            return null
        }
        if (!used.add(id)) {
            calls.remove(id)?.stage = Stage.Done
            return null
        }
        calls[id] = Call(name, arguments, provenance)
        return run
    }

    private suspend fun refuse(run: ClaudeCodeRun, id: String, reason: String, record: Boolean = true): JsonObject {
        val text = shown(reason, 200)
        lock.withLock {
            if (record) calls[id]?.stage = Stage.Done
            if (active === run) notify(run.runId, SessionEntry.Notice("harness-call-denied:$id", "harness_call_denied", "Refused a tool call: $text"))
        }
        return hookReply("PreToolUse", "deny", text)
    }

    override suspend fun canUseTool(request: IncomingRequest.CanUseTool): JsonObject {
        val id = request.toolUseId?.takeIf { it.isNotBlank() } ?: return denyReply(DENIED)
        val (run, record) = lock.withLock {
            val run = active?.takeIf { !closed }
            val record = calls[id]
            if (run == null || record == null || record.name != request.toolName || record.input != request.input || record.provenance != request.mcpServer) return denyReply(DENIED)
            when (record.stage) {
                Stage.Allowed -> {
                    record.stage = Stage.Done
                    return allowReply(record.input)
                }
                Stage.Asked -> record.stage = Stage.Asking
                else -> return denyReply(DENIED)
            }
            run to record
        }
        val call = nativeCall(record.name, record.input)
        val approval = PendingInteraction.HarnessApproval(
            InteractionId(id), record.name, describe(call), listOf(ExternalApprovalOption(ALLOW_ONCE, "Allow once", "allow_once"), ExternalApprovalOption(DENY, "Deny", "reject_once")),
            call.native?.url?.let(::host), toolCallId = ToolCallId(id),
        )
        val answer = coroutineScope {
            val job = async(start = CoroutineStart.LAZY) { binding.broker.ask(approval, ::validate) }
            val registered = lock.withLock { (active === run && record.stage == Stage.Asking).also { if (it) asking += job } }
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
        val allowed = lock.withLock {
            (answer.isAllowOnce() && !closed && active === run && record.stage == Stage.Asking).also { record.stage = Stage.Done }
        }
        return if (allowed) allowReply(record.input) else denyReply("Not approved")
    }

    override suspend fun mcpMessage(request: IncomingRequest.McpMessage): JsonObject = throw UnsupportedOperationException("MCP servers are not available in this session")

    private fun validate(answer: JsonElement) {
        require(answer == JsonNull || (answer is JsonObject && answer.keys == setOf("optionId") && answer.string("optionId") in setOf(ALLOW_ONCE, DENY))) { "Unknown Approval option" }
    }

    private fun JsonElement?.isAllowOnce() = this is JsonObject && string("optionId") == ALLOW_ONCE

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun hookReply(event: String, decision: String, reason: String? = null) = buildJsonObject {
        put("hookSpecificOutput", buildJsonObject {
            put("hookEventName", event)
            put("permissionDecision", decision)
            reason?.let { put("permissionDecisionReason", it) }
        })
    }

    private fun allowReply(input: JsonObject) = buildJsonObject {
        put("behavior", "allow")
        put("updatedInput", input)
    }

    private fun denyReply(message: String) = buildJsonObject {
        put("behavior", "deny")
        put("message", message)
        put("interrupt", false)
    }
}
