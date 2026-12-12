package kinuvo.server.store

import kinuvo.protocol.team.TeamId
import kinuvo.protocol.team.Team
import kinuvo.server.plugin.children
import kinuvo.server.plugin.copyTree
import kinuvo.server.plugin.createDirectories
import kinuvo.server.plugin.deleteTree
import kinuvo.server.plugin.exists
import kinuvo.server.plugin.isDirectory
import kinuvo.server.plugin.isFile
import kinuvo.server.plugin.isInside
import kinuvo.server.plugin.readTextOrNull
import kinuvo.server.plugin.writeAtomically
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.harness.AgentDoc
import kinuvo.harness.identityName
import kinuvo.protocol.session.SessionEntryModule
import kinuvo.protocol.approval.TrustRules
import kinuvo.protocol.agent.AgentId
import kotlinx.io.files.Path
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json

/** `<home>/agents/<id>/` directories, Teams and Workflows as files; Sessions are [sessions]. */
class FileStore(
    private val files: AgentFiles,
    private val sessions: Sessions,
) : Store, Sessions by sessions {
    private val lock = Mutex()
    private val json = Json { ignoreUnknownKeys = true; serializersModule = SessionEntryModule }

    private val teamsFile get() = Path(files.home, "teams.json")
    private fun readTeams(): List<Team> = teamsFile.readTextOrNull()?.let { json.decodeFromString(it) } ?: emptyList()
    override suspend fun teams() = lock.withLock { readTeams() }
    override suspend fun saveTeam(team: Team) { lock.withLock {
        writeAtomically(teamsFile, json.encodeToString(readTeams().filter { it.id != team.id } + team))
    } }
    override suspend fun deleteTeam(id: TeamId) { lock.withLock {
        writeAtomically(teamsFile, json.encodeToString(readTeams().filter { it.id != id }))
    } }

    init {
        if (files.agents.children().none { it.isDirectory() }) writeTemplate("default")
    }

    override suspend fun workflows(): WorkflowData = Path(files.home, "workflows.json").readTextOrNull()
        ?.let { json.decodeFromString(WorkflowData.serializer(), it) } ?: WorkflowData()

    override suspend fun saveWorkflows(data: WorkflowData) = lock.withLock {
        writeAtomically(Path(files.home, "workflows.json"), json.encodeToString(WorkflowData.serializer(), data))
    }

    override suspend fun agents(): List<Agent> =
        files.agents.children().filter { AGENT_ID.matches(it.name) && isInside(files.agents, it) && files.config(AgentId(it.name)).isFile() }.map { load(it.name) }

    override suspend fun createAgent(id: String, from: Agent?): Agent {
        require(AGENT_ID.matches(id)) { "Agent IDs use lowercase letters, digits and hyphens, up to 32 characters" }
        require(!files.agent(AgentId(id)).exists()) { "Agent '$id' already exists" }
        if (from == null) writeTemplate(id)
        else {
            require(AGENT_ID.matches(from.id.value)) { "Invalid source Agent ID" }
            require(isInside(files.agents, files.agent(from.id))) { "Source Agent path escapes storage" }
            files.agent(AgentId(id)).createDirectories()
            cloned(from.id.value).zip(cloned(id)).filter { it.first.exists() }.forEach { (src, dst) -> copyTree(src, dst) }
            listOf(AgentDoc.Memory, AgentDoc.UserNotes).forEach { writeAtomically(files.doc(AgentId(id), it), "") }
            files.updateAgentConfig(AgentId(id)) { it.copy(rules = TrustRules()) }
        }
        return load(id)
    }

    override suspend fun deleteAgent(agent: Agent) {
        require(AGENT_ID.matches(agent.id.value)) { "Not an Agent directory" }
        require(isInside(files.agents, files.agent(agent.id))) { "Agent path escapes storage" }
        sessions.sessions(agent.id).forEach { sessions.deleteSession(agent.id, it.id) }
        deleteTree(files.agent(agent.id))
    }

    override suspend fun saveConfig(agent: Agent, config: AgentConfig): Agent {
        require(AGENT_ID.matches(agent.id.value)) { "Invalid Agent ID" }
        require(isInside(files.agents, files.config(agent.id))) { "Agent path escapes storage" }
        return agent.copy(config = files.updateAgentConfig(agent.id) { config.copy(rules = it.rules) })
    }

    private fun load(id: String): Agent {
        return Agent(AgentId(id), files.doc(AgentId(id), AgentDoc.Identity).readTextOrNull()?.let(::identityName) ?: id, files.agentConfig(AgentId(id)))
    }

    private fun writeTemplate(id: String) {
        writeAtomically(files.config(AgentId(id)), Templates.config)
        Templates.docs.forEach { (doc, text) -> writeAtomically(files.doc(AgentId(id), doc), text) }
    }

    private fun cloned(id: String) = listOf(
        files.config(AgentId(id)), files.doc(AgentId(id), AgentDoc.Identity), files.doc(AgentId(id), AgentDoc.Soul), files.skills(AgentId(id)), files.mcp(AgentId(id)), files.env(AgentId(id)),
    )

    companion object {
        private val AGENT_ID = Regex("[a-z0-9][a-z0-9-]{0,31}")
    }
}
