package kinuvo.server

import kinuvo.harness.Agent
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.store.AgentFiles
import kinuvo.server.store.FileAgentDocs
import kinuvo.server.store.FileRoutineRepository
import kinuvo.server.store.FileSkillRepository
import kinuvo.server.store.FileStore
import kinuvo.server.store.FileTrustRules
import kinuvo.server.store.RoomSessions
import kinuvo.server.store.Sessions
import kinuvo.sources.Sources
import kinuvo.sources.system
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random

/** Sessions in an in-memory database that opens on the dispatcher of the first coroutine to use it, i.e. the test scheduler. */
internal class LazySessions(private val open: suspend () -> Sessions) : Sessions {
    private val lock = Mutex()
    private var opened: Sessions? = null
    private suspend fun delegate() = opened ?: lock.withLock { opened ?: open().also { opened = it } }

    override suspend fun sessions(agentId: AgentId) = delegate().sessions(agentId)
    override suspend fun session(agentId: AgentId, sessionId: SessionId) = delegate().session(agentId, sessionId)
    override suspend fun sessionDetails(agentId: AgentId, sessionId: SessionId) = delegate().sessionDetails(agentId, sessionId)
    override suspend fun committedEntries(agentId: AgentId, sessionId: SessionId, after: Int, cutoff: Int, limit: Int) = delegate().committedEntries(agentId, sessionId, after, cutoff, limit)
    override suspend fun entryCount(agentId: AgentId, sessionId: SessionId) = delegate().entryCount(agentId, sessionId)
    override suspend fun createSession(agentId: AgentId, instructions: String, routine: RoutineRef?) = delegate().createSession(agentId, instructions, routine)
    override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>) = delegate().appendAll(agentId, sessionId, entries)
    override suspend fun deleteSession(agentId: AgentId, sessionId: SessionId) = delegate().deleteSession(agentId, sessionId)
    override suspend fun tombstone(agentId: AgentId, sessionId: SessionId, positions: Set<Int>, at: Long) = delegate().tombstone(agentId, sessionId, positions, at)
    override suspend fun entries(agentId: AgentId, sessionId: SessionId) = delegate().entries(agentId, sessionId)
    override suspend fun append(agentId: AgentId, sessionId: SessionId, entry: SessionEntry) = delegate().append(agentId, sessionId, entry)
}

/** A Store over [files] with Sessions in an in-memory database. */
internal fun fileStoreOverMemory(files: AgentFiles, sources: Sources = Sources.system()) = FileStore(files, LazySessions { RoomSessions(inMemoryDatabase(files.home), sources) })

/** A fresh Kinuvo home in a temp folder with file-backed repositories and in-memory Sessions. */
class TestHome(sources: Sources = Sources.system(), database: KinuvoDatabase? = null) {
    val files = AgentFiles(Path(SystemTemporaryDirectory, "kinuvo-test-${Random.nextLong().toULong().toString(16)}"))
    private val sessions: Sessions = LazySessions { RoomSessions(database ?: inMemoryDatabase(files.home), sources) }
    val store = FileStore(files, sessions)
    val docs = FileAgentDocs(files)
    val trustRules = FileTrustRules(files)
    val routineRepository = FileRoutineRepository(files)
    val skills = FileSkillRepository(files, userHome = null)
    val agent: Agent = runBlocking { store.agents().single() }

    /** A new Store over the same files and Sessions, as after a restart. */
    fun reopenedStore() = FileStore(files, sessions)
}
