package kinuvo.server.execution

import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.server.plugin.children
import kinuvo.server.plugin.isFile
import kinuvo.server.plugin.readBytes
import kinuvo.server.plugin.readTextOrNull
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.storage.ExecutionBindingRow
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.store.AgentFiles
import kinuvo.sources.Sources
import kotlinx.coroutines.CancellationException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/** Where the execution recovery sidecar files of an imported home are kept, readable only by their owner. */
class ExecutionArchive(home: Path) {
    private val root = Path(home, "archive", "execution")

    fun file(agentId: AgentId, sessionId: SessionId) = Path(root, agentId.value, "${sessionId.value}.json")

    fun delete(agentId: AgentId, sessionId: SessionId) = SystemFileSystem.delete(file(agentId, sessionId), mustExist = false)
}

/** The execution bindings store could not be imported or archived; its sources are kept. */
class ExecutionImportFailed(reason: String, cause: Throwable? = null) :
    IllegalStateException("The execution bindings store could not be imported: $reason. Its files were kept.", cause)

/**
 * Imports the execution recovery sidecar files (`agents/<id>/sessions/<session>.execution.json`) of an earlier release
 * into the database. Imports at start while the store has no import receipt, in one transaction with the receipt, so a
 * failed import retries. Once the receipt exists each source is archived by copy, verified and deleted, resuming after a crash.
 */
internal class ExecutionImport(private val files: AgentFiles, private val database: KinuvoDatabase, private val archive: ExecutionArchive, private val kinuvoSources: Sources) {
    private class Source(val agentId: AgentId, val sessionId: SessionId, val file: Path)

    suspend fun run() {
        val sources = sources()
        if (!database.executionBindings.imported()) {
            try {
                database.executionBindings.import(kinuvoSources.clock.now().toEpochMilliseconds(), sources.map { row(it) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ExecutionImportFailed(e.message ?: e::class.simpleName.orEmpty(), e)
            }
        }
        for (source in sources) archive(source)
    }

    private fun row(source: Source): ExecutionBindingRow {
        val body = requireNotNull(source.file.readTextOrNull()) { "the file is unreadable" }
        val record = ProtocolJson.decodeFromString(ExecutionRecovery.serializer(), body)
        require(record.agentId == source.agentId && record.sessionId == source.sessionId) { "identity mismatch" }
        return ExecutionBindingRow(record.agentId, record.sessionId, body)
    }

    private fun archive(source: Source) {
        val bytes = source.file.readBytes()
        val copy = archive.file(source.agentId, source.sessionId)
        try {
            writeAtomically(copy, bytes, private = true)
            check(copy.readBytes().contentEquals(bytes)) { "the copy differs from its source" }
        } catch (e: Exception) {
            throw ExecutionImportFailed("archiving ${source.file} failed (${e.message})", e)
        }
        SystemFileSystem.delete(source.file, mustExist = false)
    }

    private fun sources(): List<Source> = files.agents.children().flatMap { directory ->
        val agentId = AgentId(directory.name)
        if (!AGENT_NAME.matches(directory.name)) emptyList() else files.sessions(agentId).children().filter { it.isFile() && it.name.endsWith(EXTENSION) }.mapNotNull { file ->
            val id = file.name.removeSuffix(EXTENSION)
            if (SESSION_NAME.matches(id)) Source(agentId, SessionId(id), file) else null
        }
    }

    companion object {
        private const val EXTENSION = ".execution.json"
        private val AGENT_NAME = Regex("[A-Za-z0-9_-]{1,128}")
        private val SESSION_NAME = Regex("[A-Za-z0-9_-]{1,128}")
    }
}
