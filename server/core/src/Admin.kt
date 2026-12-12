package kinuvo.server

import arrow.core.raise.Raise
import arrow.core.raise.context.ensure
import arrow.core.raise.context.raise

import kinuvo.harness.Agent
import kinuvo.harness.AgentDoc
import kinuvo.harness.ExecModes
import kinuvo.server.skills.Skill
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.model.*
import kinuvo.protocol.provider.ProviderError
import kinuvo.protocol.session.*
import kinuvo.protocol.skill.*
import kinuvo.protocol.tool.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Changes Agents, their Skills and MCP servers on disk for clients. Runs pick the changes up when they next start. */
class Admin(private val harness: AgentRuntime, private val runs: Runs, private val onAgentsChanged: (List<AgentInfo>) -> Unit) {
    private val store get() = harness.store
    private val docs get() = harness.docs
    /** Changes are read-modify-write on files, so they go one at a time. */
    private val lock = Mutex()

    suspend fun agents(): List<AgentInfo> = store.agents().map { it.info() }

    suspend fun findAgent(id: AgentId): Agent? = store.agents().firstOrNull { it.id == id }

    context(_: Raise<AgentError>)
    suspend fun agent(id: AgentId): Agent = findAgent(id) ?: raise(AgentError.NotFound(id))

    suspend fun details(agent: Agent) = AgentDetails(
        agent.info(), agent.settings(), docs.read(agent.id, AgentDoc.Identity), docs.read(agent.id, AgentDoc.Soul), harness.trustRules.get(agent.id), docs.read(agent.id, AgentDoc.UserNotes),
    )

    context(_: Raise<AgentError>)
    suspend fun create(p: CreateAgentParams): AgentInfo = lock.withLock {
        ensure(store.agents().none { it.id == p.agentId }) { AgentError.Conflict("Agent '${p.agentId}' already exists") }
        val source = p.cloneFrom?.let { agent(it) }
        val agent = invalid { store.createAgent(p.agentId.value, source) }
        runs.reopen(agent.id)
        p.name?.let { name -> docs.update(agent.id, AgentDoc.Identity) { titled(it, name) } }
        onAgentsChanged(agents())
        return agent(agent.id).info()
    }

    context(_: Raise<AgentError>)
    suspend fun update(p: UpdateAgentParams): AgentDetails = lock.withLock {
        val agent = agent(p.agentId)
        val before = agent.info()
        val old = agent.config
        p.provider?.let {
            invalid { harness.requireModelProvider(it) }
            ensure(!p.model.isNullOrBlank() || harness.providerId(it) == harness.providerId(old.provider)) { AgentError.Invalid("Choose a model with its provider") }
        }
        p.approvals?.let { ensure(it in Tolerance.ids) { AgentError.Invalid("approvals must be one of ${Tolerance.ids.joinToString()}") } }
        // A tool this Server no longer has may linger in the config; it doesn't block changes and is dropped on save.
        p.tools?.let { tools -> ensure(tools.all { it in TOOLS || it in old.tools }) { AgentError.Invalid("tools must be among ${TOOLS.joinToString()}") } }
        p.exec?.takeIf { it != old.exec }?.let { invalid { requireExec(it) } }
        val config = old.copy(
            avatar = p.avatar ?: old.avatar,
            provider = harness.providerId(p.provider ?: old.provider),
            model = p.model?.trim()?.ifEmpty { null } ?: old.model,
            reasoning = p.reasoning ?: old.reasoning,
            approvals = p.approvals ?: old.approvals,
            exec = p.exec ?: old.exec,
            workspace = p.workspace ?: old.workspace,
            tools = p.tools?.filter { it in TOOLS } ?: old.tools,
            container = p.container ?: old.container,
            ssh = p.ssh ?: old.ssh,
        )
        val execChanged = config.exec != old.exec || config.workspace != old.workspace || config.container != old.container || config.ssh != old.ssh
        if (execChanged && runs.anyActive(sessionIds(agent))) raise(AgentError.ShellInUse)
        if (config != old) store.saveConfig(agent, config)
        p.identity?.let { docs.write(agent.id, AgentDoc.Identity, it) }
        p.name?.let { name -> docs.update(agent.id, AgentDoc.Identity) { titled(it, name) } }
        p.userNotes?.let { docs.write(agent.id, AgentDoc.UserNotes, it) }
        p.soul?.let { docs.write(agent.id, AgentDoc.Soul, it) }
        p.rules?.let { rules -> harness.trustRules.update(agent.id) { rules.clean() } }
        if (execChanged) harness.release(agent)
        else if ("browser" in old.tools && "browser" !in config.tools) harness.browser?.release(agent.id)
        val updated = agent(agent.id)
        if (updated.info() != before) onAgentsChanged(agents())
        details(updated)
    }

    fun imageModel() = harness.imageModel

    context(_: Raise<ProviderError>)
    suspend fun saveImageModel(model: ProviderModelRef?): ProviderModelRef? {
        if (model != null) {
            val provider = harness.modelProviders.firstOrNull { it.id == model.provider }
            if (provider?.images == null || attempt { provider.models() }.none { it.id == model.model && "image" in it.output.orEmpty() }) raise(ProviderError.Invalid("Choose a model that generates images"))
        }
        harness.imageModel = model
        return imageModel()
    }

    suspend fun serverRules() = harness.trustRules.server()

    suspend fun saveServerRules(rules: TrustRules): TrustRules {
        harness.trustRules.updateServer { rules.clean() }
        return harness.trustRules.server()
    }

    context(_: Raise<AgentError>)
    suspend fun testExec(p: TestExecParams): ExecTestResult {
        val agent = agent(p.agentId)
        val check = harness.execCheck ?: return ExecTestResult(error = "This Server can't run a shell")
        runCatching { requireExec(p.exec) }.onFailure { return ExecTestResult(error = it.message) }
        val config = runCatching { agent.config.copy(exec = p.exec, workspace = p.workspace.map { it.trim() }.filter { it.isNotEmpty() }, container = p.container, ssh = p.ssh) }
            .getOrElse { return ExecTestResult(error = it.message) }
        return check.check(agent.copy(config = config), p.command?.takeIf { it.isNotBlank() })
    }

    context(_: Raise<AgentError>)
    suspend fun delete(id: String) = lock.withLock {
        val agent = agent(AgentId(id))
        if (store.agents().size <= 1) raise(AgentError.OnlyAgent)
        if (!runs.close(agent, sessionIds(agent))) raise(AgentError.Running(agent.id))
        try {
            harness.release(agent)
            harness.browser?.deleteAgent(agent.id)
            store.deleteAgent(agent)
            harness.mcp.removeAgent(agent.id)
        } catch (e: Exception) {
            runs.reopen(AgentId(id))
            throw e
        }
        onAgentsChanged(agents())
    }

    context(_: Raise<SkillError>)
    suspend fun skills(id: AgentId): List<SkillInfo> = skills(skillAgent(id))

    private suspend fun skills(agent: Agent): List<SkillInfo> {
        val seen = mutableSetOf<String>()
        return harness.skills.all(agent).distinctBy { it.scope to it.name }.map { it.info(active = seen.add(it.name)) }
    }

    context(_: Raise<SkillError>)
    suspend fun skill(id: AgentId, name: String, scope: ConfigScope?): SkillDetails {
        val agent = skillAgent(id)
        val skill = harness.skills.all(agent).firstOrNull { it.name == name && (scope == null || it.scope == scope) }
            ?: raise(SkillError.NoSkill(name))
        return SkillDetails(skills(agent).first { it.name == name && it.scope == skill.scope }, harness.skills.content(skill), harness.skills.resources(skill))
    }

    context(_: Raise<SkillError>)
    suspend fun saveSkill(p: SaveSkillParams): SkillInfo = lock.withLock {
        val agent = skillAgent(p.agentId)
        try {
            harness.skills.save(agent, p.scope, p.name, p.content, p.files)
        } catch (e: IllegalArgumentException) {
            raise(SkillError.Invalid(e.message ?: e.toString()))
        }
        skills(agent).first { it.name == p.name && it.scope == p.scope }
    }

    context(_: Raise<SkillError>)
    suspend fun deleteSkill(p: SkillParams) = lock.withLock {
        val agent = skillAgent(p.agentId)
        val scope = p.scope ?: skills(agent).firstOrNull { it.name == p.name }?.scope ?: raise(SkillError.NoSkill(p.name))
        if (scope == ConfigScope.External) raise(SkillError.Invalid("Skills in extra skill folders are read-only"))
        if (!harness.skills.delete(agent, scope, p.name)) raise(SkillError.NotInScope(p.name, scope.name.lowercase()))
    }

    /** Runs [block], whose `require` failures are the caller's: a setting or ID the Server can't accept. */
    context(_: Raise<AgentError>)
    private inline fun <T> invalid(block: () -> T): T =
        try { block() } catch (e: IllegalArgumentException) { raise(AgentError.Invalid(e.message ?: "Invalid request")) }

    context(_: Raise<SkillError>)
    private suspend fun skillAgent(id: AgentId): Agent = findAgent(id) ?: raise(SkillError.NoAgent(id))

    private fun requireExec(mode: String) = require(mode == ExecModes.NONE || harness.integrations[Integration.Exec].orEmpty().contains(mode)) {
        "This Server can't run a shell on '$mode'"
    }

    private suspend fun sessionIds(agent: Agent) = store.sessions(agent.id).map { it.id }

    private fun Agent.info() = AgentInfo(id, name, config.exec, config.avatar)

    private fun Agent.settings() = AgentSettings(config.model, config.reasoning, Tolerance.of(config.approvals).id, config.exec, config.workspace, config.tools, harness.providerId(config.provider), config.container, config.ssh)

    private fun TrustRules.clean(): TrustRules {
        fun List<String>.tidy() = map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return TrustRules(trusted.tidy(), shell.tidy(), DenyRules(deny.tools.tidy(), deny.shell.tidy()))
    }

    private fun Skill.info(active: Boolean) = SkillInfo(name, description, userInvocable, modelInvocable, scope, active)

    private companion object {
        val TOOLS = ToolNames.OPTIONAL

        /** [identity] with its `# Title` line set to [name]. */
        fun titled(identity: String, name: String): String {
            val lines = identity.lines()
            val i = lines.indexOfFirst { it.startsWith("# ") }
            return if (i >= 0) lines.toMutableList().apply { set(i, "# $name") }.joinToString("\n") else "# $name\n\n$identity"
        }
    }
}
