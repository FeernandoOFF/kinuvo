package kinuvo.server

import kinuvo.harness.HarnessGates
import kinuvo.harness.Agent
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessVerdict
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.approval.TrustRules
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.server.plugin.Action
import kinuvo.server.plugin.Assessment
import kinuvo.server.plugin.ShellCommand
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.ToolKind
import kinuvo.server.plugin.policyKey
import kinuvo.server.plugin.string
import kinuvo.server.plugin.withToolKey
import kinuvo.server.tools.ToolScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** What happens to a tool call: it runs, waits for an Approval, or is refused by a Deny rule. */
sealed interface Verdict {
    data object Run : Verdict
    /** [trustKeys] are what "Always allow" would save; empty when it can't be offered. */
    data class Ask(val assessment: Assessment, val trustKeys: List<String>) : Verdict
    data class Block(val reason: String) : Verdict
}

/** The name the built-in harness and its tests used before [Policy] decided every harness's calls. */
typealias ApprovalPolicy = Policy

/**
 * Decides which tool calls of one Agent run, need an Approval or are blocked, for any harness, in ADR 0055's order:
 * Deny rules, the Tool scope, mandatory asks, Strict, then each action's Risk against the [tolerance] as the scope caps
 * it, which Trust rules lift only down to an action's floor. A shell command that can't be fully checked is always
 * asked about, or refused when any shell Deny rule exists. Deterministic: the model has no say.
 */
class Policy(
    private val agent: Agent,
    private val rules: TrustRulesRepository,
    val tolerance: Tolerance = Tolerance.of(agent.config.approvals),
    private val session: SessionTrust.Scope? = null,
    private val scope: ToolScope = ToolScope.All,
    private val ceiling: PolicyCeiling? = null,
) {
    /** Null admits this adapter; a reason refuses it before any tool can execute. */
    suspend fun admission(gates: HarnessGates, mandatoryIdentityAsk: Boolean = false): String? {
        ceiling?.let { inherited(it).admission(gates, mandatoryIdentityAsk || it.mandatoryAsk)?.let { reason -> return reason } }
        if (gates.unproven.isNotEmpty()) return "No proven Policy gate or verified disablement for: ${gates.unproven.joinToString()}."
        if (!gates.hasTools || gates.toolIdentity) return null
        if (rules().deny.tools.isNotEmpty()) return "This harness cannot enforce identity-based Deny rules."
        if (scope.restricted) return "This harness cannot enforce the Tool scope."
        if (scope.mandatoryAsks || mandatoryIdentityAsk) return "This harness cannot enforce identity-based mandatory asks."
        return null
    }

    suspend fun decide(tool: Tool, args: String = "{}"): Verdict {
        ceiling?.let { limit ->
            val inherited = inherited(limit).decide(tool, args)
            if (inherited is Verdict.Block) return inherited
            val action = runCatching { Json.parseToJsonElement(args).jsonObject.string("action") }.getOrNull()
            val launches = when (tool.coreMetadata?.name ?: tool.identity?.localId ?: tool.descriptor.name) {
                ToolNames.TASKS -> action in setOf("create", "update")
                // A Reminders Task provider dispatches reminders in Agent-assigned lists.
                "reminders_create", "reminders_update" -> true
                ToolNames.WORKFLOWS -> action in setOf("save", "run", "retry")
                ToolNames.SCHEDULE -> action in setOf("create", "update", "resume", "run")
                else -> false
            }
            if (launches) return Verdict.Block("This automation cannot enforce the inherited Policy ceiling.")
            val local = Policy(agent, rules, tolerance, session, scope).decide(tool, args)
            if (local is Verdict.Block) return local
            if (limit.mandatoryAsk) return ask(tool.assess(runCatching { Json.parseToJsonElement(args).jsonObject }.getOrElse { JsonObject(emptyMap()) }), emptyList())
            if (inherited is Verdict.Ask) return inherited.copy(trustKeys = emptyList())
            return local
        }
        val key = tool.policyKey
        val rules = sessionRules()
        val json = runCatching { Json.parseToJsonElement(args).jsonObject }.getOrElse { JsonObject(emptyMap()) }
        val command = if (tool.kind == ToolKind.Shell) json.string("command")?.let(ShellCommand::parse) else null
        blocked(tool.identity, command, rules)?.let { return Verdict.Block(it) }
        if (!scope.allows(tool)) return Verdict.Block(OUTSIDE_SCOPE)
        if (tool.kind == ToolKind.AskUser) return Verdict.Run
        val assessment = tool.assess(json).let { if (tool.kind == ToolKind.Shell) it else it.withToolKey(tool.descriptor.name, key) }
        if (tool.kind == ToolKind.Shell && assessment.actions.any { !it.checked }) return unchecked(assessment, rules)
        val saved = if (tool.kind == ToolKind.Shell) rules.shell.map(ShellCommand::words) else rules.trusted.map { it.split(' ') }
        return judge(assessment, scope.mustAsk(tool), saved)
    }

    /**
     * A call an external harness asks about. Its category and risk are the harness's own claims, so it is assessed as
     * High risk with no Trust rule lifting it: it runs only under Full, as before this engine. Its shell command, when it
     * names one, still meets the Deny rules, and one that can't be checked is asked about, or refused when Deny rules
     * exist; a narrowed Tool scope, which names only Kinuvo's tools, refuses it. A native call is decided as a tool of its
     * identity, so Deny rules, scopes and mandatory asks apply to it, and is assessed the same way; a malformed one is refused.
     */
    suspend fun decide(call: HarnessToolCall): Verdict {
        call.native?.let {
            val tool = NativeTool.of(call, it) ?: return Verdict.Block("Blocked: this harness's tool call is malformed.")
            return decide(tool, tool.policyArguments)
        }
        ceiling?.let { limit ->
            val inherited = inherited(limit).decide(call)
            if (inherited is Verdict.Block) return inherited
            val local = Policy(agent, rules, tolerance, session, scope).decide(call)
            if (local is Verdict.Block) return local
            if (limit.mandatoryAsk) return Verdict.Block("This harness cannot enforce identity-based mandatory asks.")
            return if (inherited is Verdict.Ask) inherited.copy(trustKeys = emptyList()) else local
        }
        val rules = sessionRules()
        val command = call.command?.let(ShellCommand::parse)
        blocked(null, command, rules)?.let { return Verdict.Block(it) }
        if (scope.restricted) return Verdict.Block(OUTSIDE_SCOPE)
        if (rules.deny.tools.isNotEmpty() || scope.mandatoryAsks) return Verdict.Block("This harness cannot enforce identity-based restrictions.")
        val assessment = Assessment(listOf(Action(Risk.High, listOf(call.title), trustable = false, floor = Risk.High)))
        if (call.executes && command?.assess(emptyList())?.actions?.all { it.checked } != true) return unchecked(assessment, rules)
        return judge(assessment, mustAsk = false, saved = emptyList())
    }

    /** Whether a Deny rule or the run's scope refuses [tool] whatever its arguments, e.g. to leave it out of what a run offers. */
    suspend fun refuses(tool: Tool): Boolean =
        ceiling?.let { inherited(it).refuses(tool) } == true || blocked(tool.identity, null, rules()) != null || !scope.allows(tool)

    private fun inherited(limit: PolicyCeiling) = Policy(agent, object : TrustRulesRepository {
        override suspend fun get(agentId: AgentId) = TrustRules(deny = limit.deny)
        override suspend fun update(agentId: AgentId, transform: (TrustRules) -> TrustRules) = error("Ceilings are immutable")
    }, Tolerance.of(limit.tolerance), scope = limit.scopes.fold(ToolScope.All) { scope, s ->
        scope.child(ToolScope(s.names, s.groups, s.toolsets, s.tolerance?.let(Tolerance::of), s.ask))
    })

    /** A command that can't be fully checked, e.g. one running inline code, never runs unasked under any tolerance. */
    private fun unchecked(assessment: Assessment, rules: TrustRules) =
        if (rules.deny.shell.isNotEmpty()) Verdict.Block("Blocked: this command can't be checked against the Deny rules.") else ask(assessment, emptyList())

    private fun judge(assessment: Assessment, mustAsk: Boolean, saved: List<List<String>>): Verdict {
        if (mustAsk || assessment.actions.any { it.alwaysAsk }) return ask(assessment, emptyList())
        val limit = scope.tolerance(tolerance).autoUpTo ?: return ask(assessment, emptyList())
        fun trusted(a: Action) = saved.any(a::matches)
        val pending = assessment.actions.filter { a -> a.risk > limit && !(a.floor <= limit && trusted(a)) }
        return if (pending.isEmpty()) Verdict.Run else ask(assessment, pending.takeIf { p -> p.none { !it.trustable || trusted(it) } }.orEmpty())
    }

    private suspend fun sessionRules() = rules().let { r ->
        session?.get()?.let { s -> r.copy(trusted = (r.trusted + s.trusted).distinct(), shell = (r.shell + s.shell).distinct()) } ?: r
    }

    private fun ask(assessment: Assessment, pending: List<Action>) = Verdict.Ask(assessment, pending.map { ShellCommand.quote(it.key) }.distinct())

    private fun blocked(identity: ToolIdentity?, command: ShellCommand?, rules: TrustRules): String? {
        rules.deny.blockedTool(identity)?.let { return "Blocked by the Deny rule for $it." }
        if (command == null) return null
        command.blocked()?.let { return "Blocked: this command $it." }
        return rules.deny.shell.firstOrNull(command::matches)?.let { "Blocked by the Deny rule `$it`." }
    }

    /** Saves [Verdict.Ask.trustKeys] so the same calls run without asking. */
    suspend fun trust(tool: Tool, keys: List<String>) {
        if (keys.isNotEmpty()) rules.update(agent.id) { it.trusting(tool, keys) }
    }

    /** Like [trust], but only for this Session; returns false when the run has no Session to remember it in. */
    fun trustForSession(tool: Tool, keys: List<String>): Boolean {
        val session = session ?: return false
        if (keys.isNotEmpty()) session.update { it.trusting(tool, keys) }
        return true
    }

    suspend fun rules(): TrustRules = rules.effective(agent.id)

    private companion object {
        const val OUTSIDE_SCOPE = "Tool is outside this run’s scope."
    }
}

fun Verdict.toHarness(): HarnessVerdict = when (this) {
    Verdict.Run -> HarnessVerdict.Allow
    is Verdict.Ask -> HarnessVerdict.Ask
    is Verdict.Block -> HarnessVerdict.Deny(reason)
}

private fun TrustRules.trusting(tool: Tool, keys: List<String>) =
    if (tool.kind == ToolKind.Shell) copy(shell = (shell + keys).distinct())
    else copy(trusted = (trusted + if (tool.kind == ToolKind.ComputerAction) keys else listOf(tool.policyKey)).distinct())
