package kinuvo.app.agent

import kinuvo.app.onboarding.*
import kinuvo.app.connection.*
import kinuvo.protocol.*
import kinuvo.protocol.agent.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.device.Links
import kinuvo.protocol.execution.*
/** An external Agent's instructions, Memory, Skills and tools belong to its harness, not Kinuvo. */
val AgentInfo.external get() = executionKind != ExecutionKind.Native

fun sessionBrowserAvailable(agent: AgentInfo?, server: ServerCapabilities?) =
    agent != null && agent.executionKind != ExecutionKind.Remote && server.supports(ServerFeature.Browser)

/** Harnesses Kinuvo drives natively through their CLI, each tool call decided by its Policy. */
val ExecutionKind.cli get() = this == ExecutionKind.ClaudeCode || this == ExecutionKind.Codex

/** Harnesses that run on the Server's own machine, in each Agent's working folder: an ACP command or a native CLI. */
val ExecutionKind.local get() = this == ExecutionKind.Acp || cli

/** The CLI harness's name and command; the same for any other kind. */
val ExecutionKind.cliName get() = if (this == ExecutionKind.Codex) "Codex" else "Claude Code"
val ExecutionKind.cliCommand get() = if (this == ExecutionKind.Codex) "codex" else "claude"

val HarnessConnectionStatus.kind get() = when (config.connection) {
    is ExecutionConnection.Acp -> ExecutionKind.Acp
    is ExecutionConnection.ClaudeCode -> ExecutionKind.ClaudeCode
    is ExecutionConnection.Codex -> ExecutionKind.Codex
    is ExecutionConnection.Remote -> ExecutionKind.Remote
    ExecutionConnection.BuiltIn -> ExecutionKind.Native
}

/** The selected Server's machine as labels name it: its own name, or "this device" only when it's embedded here. */
fun serverLabel(ready: Connection.Ready): String =
    if (ready.server == Server.Embedded) "this device" else ready.client.lastConnect?.serverName ?: ready.server.label

/** Whether the Server says it runs Agents in other harnesses; older Servers don't say, and don't. */
val ServerCapabilities?.runsHarnesses get() = this?.integrations?.get(Integration.Harness.name).orEmpty().isNotEmpty()

/** The name of the harness that runs [agent]: Kinuvo, its ACP command's name, or the remote Server. */
fun harnessName(agent: AgentInfo, connections: List<HarnessConnectionStatus>?): String = when (agent.executionKind) {
    ExecutionKind.Native -> "Kinuvo"
    else -> connections?.firstOrNull { it.config.id == agent.connectionId }?.config?.name ?: when (agent.executionKind) { ExecutionKind.Acp -> "ACP agent"; ExecutionKind.ClaudeCode, ExecutionKind.Codex -> agent.executionKind.cliName; else -> "Kinuvo" }
}

/**
 * Where [agent] runs, naming the machine: "Kinuvo on Mac mini", "Claude Code on Mac mini". [server] is the selected
 * Server's name, "this device" only when it is embedded in the Device showing it.
 */
fun runsOn(agent: AgentInfo, connections: List<HarnessConnectionStatus>?, server: String): String =
    "${harnessName(agent, connections)} on ${agent.host ?: server}"

/** The rail's second line for an external Agent, e.g. "Claude Code · Mac mini"; none for Kinuvo's own. */
fun railSubtitle(agent: AgentInfo, connections: List<HarnessConnectionStatus>?, server: String): String? = when (agent.executionKind) {
    ExecutionKind.Native -> null
    ExecutionKind.Acp, ExecutionKind.ClaudeCode, ExecutionKind.Codex -> "${harnessName(agent, connections)} · ${agent.host ?: server}"
    ExecutionKind.Remote -> agent.host ?: server
}

fun ExecutionReadiness.state(): CapabilityState = when {
    online -> CapabilityState()
    reasonCode == "unsupported" -> CapabilityState.unsupported(reason ?: "Not available on this Server")
    else -> CapabilityState.unavailable(reason ?: "Not checked yet", reasonCode ?: NotChecked)
}

private const val NotChecked = "not_checked"

enum class ReadinessTone { Ready, Neutral, Warning, Danger }
enum class ReadinessAction { CheckAgain, Edit, Remove }

/** How a harness's readiness reads: a pill, what's wrong naming the machine, and what can fix it. */
data class Readiness(val pill: String, val tone: ReadinessTone, val message: String? = null, val actions: List<ReadinessAction> = emptyList()) {
    val ready get() = tone == ReadinessTone.Ready
}

/**
 * [harness] runs on [host]; [command] is an ACP command's executable and [agent] the Agent's name. Unknown reason
 * codes show the Server's reason as it is.
 */
fun readiness(state: CapabilityState, harness: String, host: String, agent: String? = null, command: String? = null, native: Boolean = false): Readiness {
    if (state.actionable) return Readiness("Ready", ReadinessTone.Ready)
    val check = listOf(ReadinessAction.CheckAgain)
    return when (state.reasonCode) {
        "archived" -> Readiness("Archived", ReadinessTone.Neutral, state.reason ?: "This Agent is archived. Saved Sessions are read-only.")
        "checking" -> Readiness("Checking…", ReadinessTone.Neutral)
        NotChecked -> Readiness("Not checked", ReadinessTone.Neutral, state.reason, check)
        "not_found" -> Readiness("Not found", ReadinessTone.Danger,
            "No ${command?.let { "\"$it\"" } ?: harness} on $host. Install it there, then check again.", check + ReadinessAction.Edit)
        "needs_sign_in" -> Readiness("Needs sign-in", ReadinessTone.Warning, "$harness on $host isn't signed in. Sign in with $harness itself on $host, then check again.", check)
        "session_lost" -> Readiness("Session ended", ReadinessTone.Warning, state.reason
            ?: "This Session's harness connection ended. Its transcript is saved, but continuing it isn't supported yet. Start a new Session to chat.")
        "host_offline" -> Readiness("Offline", ReadinessTone.Neutral, "$host is offline. ${agent ?: harness} can't reply until it's back.", check)
        "unpaired" -> Readiness("Unlinked", ReadinessTone.Danger, "$host no longer accepts this Server. Link it again.")
        "access_revoked" -> Readiness("Access revoked", ReadinessTone.Danger, "$host no longer shares Agents with this Server. Ask for a new link code there, then link again.",
            listOf(ReadinessAction.Edit))
        "agent_gone" -> Readiness("Removed", ReadinessTone.Danger, "$host no longer shares ${agent ?: "this Agent"}.", listOf(ReadinessAction.Remove))
        "incompatible" -> Readiness("Update needed", ReadinessTone.Warning,
            if (native) "$harness on $host isn't a version or setup Kinuvo can enforce its Policy on. Update it there, then check again."
            else "$harness on $host doesn't speak the ACP version Kinuvo needs. Update it there, then check again.", check)
        "unavailable" -> Readiness("Unavailable", ReadinessTone.Neutral, state.reason, check)
        "unsupported" -> Readiness("Not on this Server", ReadinessTone.Neutral, state.reason)
        else -> Readiness("Error", ReadinessTone.Danger, state.reason, check)
    }
}

fun readiness(status: HarnessConnectionStatus, host: String) = readiness(status.readiness.state(), status.config.name, status.config.host ?: host,
    command = when (val c = status.config.connection) { is ExecutionConnection.Acp -> c.command.firstOrNull(); is ExecutionConnection.ClaudeCode -> c.executable; is ExecutionConnection.Codex -> c.executable; else -> null },
    native = status.kind.cli)

/** Probes that leave nothing to run: a missing command, an ACP version Kinuvo can't use, or a Server that can't run commands. */
private val Unusable = setOf("not_found", "incompatible", "unsupported")

/** An ID from [name] that none of [taken] has. */
fun uniqueId(name: String, taken: Collection<String>, fallback: String = "agent"): String {
    val base = name.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { fallback }
    return generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base-$it" }.first { it !in taken }
}

/**
 * An ACP command being added or edited: [command] runs as given with [args] passed literally, one per row, never through
 * a shell, and [environment] rows added to the Server's own environment. [probe] is the last check, of [probed].
 */
data class AcpForm(
    val id: String? = null,
    val name: String = "",
    val command: String = "",
    val args: List<String> = emptyList(),
    val environment: List<Pair<String, String>> = emptyList(),
    val probe: ExecutionProbe? = null,
    val probed: ExecutionConnection.Acp? = null,
    val checking: Boolean = false,
) {
    /** The command line, blank argument rows dropped. */
    val argv get() = listOf(command.trim()) + args.filter { it.isNotBlank() }
    /** The variables to add, blank rows dropped. */
    val env get() = environment.filter { (k, v) -> k.isNotBlank() || v.isNotBlank() }.associate { (k, v) -> k.trim() to v }
    val acp get() = ExecutionConnection.Acp(argv, env)
    /** The last check is of what's typed now. */
    val checked get() = probe != null && probed == acp
    /** Whether it looks like Codex, which keeps each account's sign-in under its own CODEX_HOME. */
    val codex get() = argv.any { "codex" in it.substringAfterLast('/') }

    fun problems(connections: List<HarnessConnectionStatus>): List<String> = buildList {
        nameProblem(connections)?.let(::add)
        commandProblem()?.let(::add)
        addAll(environmentProblems())
    }

    fun nameProblem(connections: List<HarnessConnectionStatus>) = nameProblem(name, id, connections)

    fun commandProblem(): String? {
        val cmd = command.trim()
        return when {
            cmd.isEmpty() -> "Command is required"
            cmd.any(Char::isWhitespace) -> "Put each argument on its own row under Arguments"
            '/' in cmd && !isAbsolute(cmd) -> "Use a command on the Server's PATH or an absolute path"
            else -> null
        }
    }

    fun environmentProblems() = envProblems(environment)

    /** Saving needs a check of this command that found something it can run; signing in can come later. */
    fun saveable(connections: List<HarnessConnectionStatus>) = problems(connections).isEmpty() && checked && probe?.readiness?.reasonCode !in Unusable

    fun connection(connections: List<HarnessConnectionStatus>) = HarnessConnection(
        id ?: uniqueId(name, connections.map { it.config.id }, "harness"), name.trim(), acp,
        connections.firstOrNull { it.config.id == id }?.config?.host,
    )

    companion object {
        fun of(status: HarnessConnectionStatus): AcpForm {
            val acp = status.config.connection as? ExecutionConnection.Acp
            val argv = acp?.command.orEmpty()
            return AcpForm(status.config.id, status.config.name, argv.firstOrNull().orEmpty(), argv.drop(1), acp?.environment.orEmpty().toList())
        }
    }
}

/**
 * The native CLI connection (Claude Code or Codex, per [kind]) being added or edited: [executable] is its command on the Server's PATH or an
 * absolute path, [model] an optional model name. Kinuvo's own Policy decides each tool call. [probe] is the last check, of the command in [probed];
 * it also lists the models to pick from.
 */
data class NativeForm(
    val kind: ExecutionKind = ExecutionKind.ClaudeCode,
    val id: String? = null,
    val name: String = kind.cliName,
    val executable: String = kind.cliCommand,
    val model: String = "",
    val probe: ExecutionProbe? = null,
    val probed: ExecutionConnection? = null,
    val checking: Boolean = false,
) {
    val typed: ExecutionConnection get() = connecting(model.trim().ifEmpty { null })
    /** A check covers the command, whichever model is picked after it. */
    val target: ExecutionConnection get() = connecting(null)
    val checked get() = probe != null && probed == target
    val models: List<HarnessModel> get() = probe?.models.orEmpty()

    private fun connecting(model: String?) = executable.trim().let { if (kind == ExecutionKind.Codex) ExecutionConnection.Codex(it, model) else ExecutionConnection.ClaudeCode(it, model) }

    fun problems(connections: List<HarnessConnectionStatus>): List<String> = buildList {
        nameProblem(connections)?.let(::add)
        commandProblem()?.let(::add)
        modelProblem()?.let(::add)
    }

    fun nameProblem(connections: List<HarnessConnectionStatus>) = nameProblem(name, id, connections)

    fun commandProblem(): String? {
        val cmd = executable.trim()
        return when {
            cmd.isEmpty() -> "Command is required"
            cmd.startsWith("-") || cmd.any(Char::isWhitespace) && !isAbsolute(cmd) -> "Use the ${kind.cliCommand} command on the Server's PATH or an absolute path"
            '/' in cmd && !isAbsolute(cmd) -> "Use a command on the Server's PATH or an absolute path"
            else -> null
        }
    }

    fun modelProblem() = "Model can't start with -".takeIf { model.trim().startsWith("-") }

    fun saveable(connections: List<HarnessConnectionStatus>) = problems(connections).isEmpty() && checked && probe?.readiness?.reasonCode !in Unusable

    fun connection(connections: List<HarnessConnectionStatus>) = HarnessConnection(
        id ?: uniqueId(name, connections.map { it.config.id }, "harness"), name.trim(), typed,
        connections.firstOrNull { it.config.id == id }?.config?.host,
    )

    companion object {
        /** A new form under a name none of [connections] has. */
        fun new(kind: ExecutionKind, connections: List<HarnessConnectionStatus>): NativeForm {
            val names = generateSequence(1) { it + 1 }.map { if (it == 1) kind.cliName else "${kind.cliName} $it" }
            return NativeForm(kind, name = names.first { nameProblem(it, null, connections) == null })
        }

        fun of(status: HarnessConnectionStatus): NativeForm {
            val (executable, model) = when (val c = status.config.connection) { is ExecutionConnection.Codex -> c.executable to c.model; is ExecutionConnection.ClaudeCode -> c.executable to c.model; else -> null to null }
            return NativeForm(status.kind, status.config.id, status.config.name, executable ?: status.kind.cliCommand, model.orEmpty())
        }
    }
}

private val EnvName = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

/** Variable names must be plain, each once; folders like CODEX_HOME must be absolute paths on the harness's machine. */
fun envProblems(rows: List<Pair<String, String>>): List<String> = buildList {
    val named = rows.filter { (k, v) -> k.isNotBlank() || v.isNotBlank() }.map { (k, v) -> k.trim() to v }
    named.forEach { (k, v) ->
        when {
            k.isEmpty() -> add("Each environment value needs a variable name")
            !EnvName.matches(k) -> add("$k isn't a variable name: use letters, digits and _")
            k == "CODEX_HOME" && !isAbsolute(v) -> add("$k must be an absolute path, e.g. /Users/you/.codex-work")
        }
    }
    named.groupBy { it.first }.filter { it.key.isNotEmpty() && it.value.size > 1 }.keys.forEach { add("$it is set more than once") }
}

/** A working folder must be an absolute path on the machine the harness runs on. */
fun isAbsolute(path: String) = path.startsWith("/") || Regex("^[A-Za-z]:[\\\\/]").containsMatchIn(path)

fun cwdProblem(cwd: String): String? = when {
    cwd.isBlank() -> "Working folder is required"
    !isAbsolute(cwd.trim()) -> "Use an absolute path, e.g. /Users/you/project"
    else -> null
}

/**
 * Another Kinuvo Server to run Agents from: [name] is this Server's name for it, [token] the link code its Settings ›
 * Harnesses › Share Agents made. The code is kept privately by this Server and never shown again.
 */
data class LinkForm(val name: String = "", val url: String = "", val token: String = "", val linking: Boolean = false) {
    /** The private-tunnel invite pasted into the address (bare or as a `kinuvo://link` link); it needs no address or link code. */
    val invite get() = Links.parseTailcatLink(url)

    /** The address as the Server connects to it, or null when it isn't one. */
    val address get() = runCatching { normalizeUrl(url, allowCleartext = true) }.getOrNull()

    /** Whether the link code would cross a public network unencrypted. */
    val cleartext get() = invite == null && address?.let { it.startsWith("http://") && !privateNetworkHost(it.substringAfter("://").substringBefore('/').let { a -> if (a.startsWith('[')) a.substringBefore(']') + "]" else a.substringBefore(':') }) } == true

    fun problems(connections: List<HarnessConnectionStatus>): List<String> = buildList {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) add("Name is required")
        else if (trimmed.length > AgentDraft.MaxName) add("Name is at most ${AgentDraft.MaxName} characters")
        else if (connections.any { it.config.name.trim().equals(trimmed, ignoreCase = true) }) add("Another harness is called $trimmed")
        if (invite != null) return@buildList
        if (url.isBlank()) add("Address is required")
        else if (address == null) add("Use the other Server's http(s) address")
        if (token.isBlank()) add("Link code is required")
    }

    fun connection(connections: List<HarnessConnectionStatus>): HarnessConnection {
        val id = uniqueId(name, connections.map { it.config.id }, "server")
        return HarnessConnection(id, name.trim(), ExecutionConnection.Remote(id), name.trim())
    }
}

/** Agents this Server shares with another one, as one link code; [token] is shown once, after it's made. */
data class ShareForm(val name: String = "", val agents: Set<AgentId> = emptySet(), val token: String? = null, val id: String? = null, val invite: ExposureInvite? = null, val inviting: Boolean = false) {
    fun problems(): List<String> = buildList {
        if (name.isBlank()) add("Say who it's for, e.g. the other Server's name")
        if (agents.isEmpty()) add("Pick at least one Agent")
    }
}

/** Whether the Server can make private-tunnel invites now (Tailcat sharing is on), and whether it can link Servers through one. */
val ServerCapabilities?.canInviteLink get() = supports(ServerFeature.LinkInvite)
val ServerCapabilities?.canJoinLink get() = supports(ServerFeature.LinkJoin)

/** Agents another Server may run from this one: Kinuvo's own and ACP agents, never ones this Server runs from elsewhere. */
fun shareable(agents: List<AgentInfo>) = agents.filter { it.executionKind != ExecutionKind.Remote }

/** Where a new Agent runs: Kinuvo itself, a local harness (an ACP command or Claude Code) on the selected Server's machine, or another Kinuvo Server. */
sealed interface HarnessChoice {
    data object Kinuvo : HarnessChoice
    data class Acp(val connectionId: String) : HarnessChoice
    data class Remote(val connectionId: String) : HarnessChoice
}

/** The new-Agent steps leading with where it runs; ACP Agents skip the Soul, Remote ones pick from what the other Server shares. */
fun agentSteps(choice: HarnessChoice) = when (choice) {
    HarnessChoice.Kinuvo -> listOf(HarnessStep, 4, 5)
    is HarnessChoice.Acp -> listOf(HarnessStep, 4)
    is HarnessChoice.Remote -> listOf(HarnessStep, PickStep)
}

/** Whether a harness can be picked for a new Agent: one that can't run anything here can't, one needing sign-in can. */
fun selectable(status: HarnessConnectionStatus) = status.readiness.reasonCode !in setOf("not_found", "unsupported", "unpaired")

/** A remote Agent's name here: its own, or with [host] when an Agent here already has it. */
fun remoteName(name: String, host: String, agents: List<AgentInfo>) =
    if (agents.any { it.name.trim().equals(name.trim(), ignoreCase = true) }) "$name ($host)" else name

private fun nameProblem(name: String, id: String?, connections: List<HarnessConnectionStatus>): String? {
    val trimmed = name.trim()
    return when {
        trimmed.isEmpty() -> "Name is required"
        trimmed.length > AgentDraft.MaxName -> "Name is at most ${AgentDraft.MaxName} characters"
        connections.any { it.config.id != id && it.config.name.trim().equals(trimmed, ignoreCase = true) } -> "Another harness is called $trimmed"
        else -> null
    }
}

/** What a harness's request asks in the user's words, for the tools Claude Code and Codex name; null for any other. */
fun approvalQuestion(tool: String): String? = when (tool) {
    "Bash", "shell", "exec_command", "shell_command" -> "Run this command?"
    "Write", "Edit", "MultiEdit", "NotebookEdit", "apply_patch" -> "Change this file?"
    "Read" -> "Read this file?"
    "WebFetch" -> "Open this page?"
    "WebSearch" -> "Search the web?"
    else -> null
}

enum class ApprovalOptionStyle { Primary, Outlined, Destructive }

/** ACP's permission option kinds: allowing once leads, always allowing is secondary, rejecting is destructive. */
fun approvalOptionStyle(kind: String) = when {
    kind == "allow_once" -> ApprovalOptionStyle.Primary
    kind.startsWith("reject") -> ApprovalOptionStyle.Destructive
    else -> ApprovalOptionStyle.Outlined
}
