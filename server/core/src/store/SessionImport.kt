package kinuvo.server.store

import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionEntryModule
import kinuvo.protocol.session.SessionId
import kinuvo.server.plugin.children
import kinuvo.server.plugin.isFile
import kinuvo.server.plugin.readBytes
import kinuvo.server.plugin.readTextOrNull
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.storage.ImportedSession
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.sources.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json

private val logger = KotlinLogging.logger("kinuvo.sessions.import")

/** Where the Session files of an imported home are kept, readable only by their owner. */
class SessionArchive(home: Path) {
    private val root = Path(home, "archive", "sessions")

    fun file(agentId: AgentId, sessionId: SessionId) = Path(root, agentId.value, "${sessionId.value}.jsonl")

    fun delete(agentId: AgentId, sessionId: SessionId) = SystemFileSystem.delete(file(agentId, sessionId), mustExist = false)
}

/** A store that could not be imported or archived; its sources are kept. */
class SessionImportFailed(val store: String, reason: String, cause: Throwable? = null) :
    IllegalStateException("The $store store could not be imported: $reason. Its files were kept.", cause)

/**
 * Imports the Session files (`agents/<id>/sessions`, one `.jsonl` each) of an earlier release into the database. The store imports at start while
 * it has no import receipt, in one transaction with the receipt, so a failed import retries. Once the receipt exists each
 * source is archived by copy, verified and deleted, which resumes after a crash.
 */
internal class SessionImport(private val files: AgentFiles, private val database: KinuvoDatabase, private val archive: SessionArchive, private val kinuvoSources: Sources) {
    private class Source(val agentId: AgentId, val sessionId: SessionId, val file: Path)

    private val json = Json { ignoreUnknownKeys = true; serializersModule = SessionEntryModule }

    suspend fun run() {
        val sources = sources()
        if (!database.sessions.imported(STORE)) {
            try {
                database.sessions.import(STORE, kinuvoSources.clock.now().toEpochMilliseconds(), sources.asSequence().map { ImportedSession(it.agentId, it.sessionId, entries(it)) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw SessionImportFailed(STORE, e.message ?: e::class.simpleName.orEmpty(), e)
            }
        }
        for (source in sources) archive(source)
    }

    private fun archive(source: Source) {
        val bytes = source.file.readBytes()
        val copy = archive.file(source.agentId, source.sessionId)
        try {
            writeAtomically(copy, bytes, private = true)
            check(copy.readBytes().contentEquals(bytes)) { "the copy differs from its source" }
        } catch (e: Exception) {
            throw SessionImportFailed(STORE, "archiving ${source.file} failed (${e.message})", e)
        }
        SystemFileSystem.delete(source.file, mustExist = false)
    }

    private fun sources(): List<Source> = files.agents.children().flatMap { directory ->
        val agentId = AgentId(directory.name)
        if (!AGENT_NAME.matches(directory.name)) emptyList() else files.sessions(agentId).children().filter { it.isFile() && it.name.endsWith(EXTENSION) }.mapNotNull { file ->
            val id = file.name.removeSuffix(EXTENSION)
            if (SESSION_NAME.matches(id)) Source(agentId, SessionId(id), file) else null.also { logger.warn { "session.import.skipped file=$file: not a Session ID" } }
        }
    }

    private fun entries(source: Source): List<SessionEntry> {
        val text = source.file.readTextOrNull().orEmpty()
        val lines = text.lines()
        return lines.mapIndexedNotNull { index, line ->
            if (line.isBlank()) null else try {
                json.decodeFromString(SessionEntry.serializer(), line)
            } catch (e: Exception) {
                throw CorruptSession(source.sessionId, index + 1, index == lines.lastIndex && !text.endsWith("\n"), e)
            }
        }
    }

    companion object {
        const val STORE = "sessions"
        private const val EXTENSION = ".jsonl"
        private val AGENT_NAME = Regex("[A-Za-z0-9_-]{1,128}")
        private val SESSION_NAME = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
