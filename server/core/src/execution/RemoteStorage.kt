package kinuvo.server.execution

import kotlinx.coroutines.CancellationException
import kinuvo.server.plugin.readTextOrNull
import kinuvo.server.plugin.writeAtomically
import kinuvo.harness.transcript
import kinuvo.protocol.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.plugin.exists
import kinuvo.server.SessionLog
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.jsonArray
import kotlinx.io.files.Path

fun remoteLinks(home: Path, now: () -> Long): RemoteLinks {
    val file = Path(home, "execution-links-private.json")
    val initial = file.readTextOrNull()?.let { ProtocolJson.decodeFromString(RemoteSecrets.serializer(), it) } ?: RemoteSecrets()
    return RemoteLinks(now, initial) { writeAtomically(file, ProtocolJson.encodeToString(RemoteSecrets.serializer(), it), private = true) }
}

class ExecutionStorage(private val home: Path) {
    private val catalogFile = Path(home, "execution-catalog.json")
    private val sessionsFile = Path(home, "execution-sessions.json")
    val registry = ExecutionRegistry(catalogFile.readTextOrNull()?.let { ProtocolJson.decodeFromString(ExecutionCatalog.serializer(), it) }
        ?: ExecutionCatalog(emptyList(), emptyList())) {
        writeAtomically(catalogFile, ProtocolJson.encodeToString(ExecutionCatalog.serializer(), it))
    }

    /** Legacy blob stays read-only; each record's migration identity is written through [recovery] to avoid resending it. */
    suspend fun migrate(log: SessionLog, recovery: ExecutionRecoveryStore): List<String> {
        val source = sessionsFile.readTextOrNull() ?: return emptyList()
        val backup = Path(home, "execution-sessions.legacy.json")
        if (!backup.exists()) writeAtomically(backup, source, private = true)
        if (backup.readTextOrNull() != source) return listOf("Legacy execution snapshot changed after its backup; migration stopped")
        val receiptFile = Path(home, "execution-migration.json")
        val receiptSerializer = ListSerializer(String.serializer())
        val completed = receiptFile.readTextOrNull()?.let { ProtocolJson.decodeFromString(receiptSerializer, it) }?.toMutableSet() ?: mutableSetOf()
        val failures = mutableListOf<String>()
        val array = ProtocolJson.parseToJsonElement(source).jsonArray
        val existingBySession = recovery.load().associateBy { it.sessionId }.toMutableMap()
        for ((index, value) in array.withIndex()) {
            try {
                val old = ProtocolJson.decodeFromJsonElement(ExternalSession.serializer(), value)
                val id = old.snapshot.sessionId
                val identity = "legacy:$index:${old.agentId}:$id"
                if (identity in completed) continue
                val existing = existingBySession[id]
                require(existing == null || existing.migrationId == identity) { "Recovery destination belongs to another Session" }
                require(log.agents().none { it.id == old.agentId }) { "Native owner collision" }
                val registration = registry.catalog().agents.firstOrNull { it.id == old.agentId } ?: error("Missing legacy registration")
                val record = existing ?: ExecutionRecovery(old.agentId, id, registry.configured(old.agentId), registration,
                    "migration:$index", old.snapshot.externalSessionId, lost = true, archived = registration.archived, legacyOrder = (array.size - index - 1).toLong(), migrationId = identity,
                    checkpoint = transcript(old.snapshot).mapIndexed { seq, entry -> if (entry is SessionEntry.UserMessage) entry.copy(submissionId = "migration:$index:$seq") else entry })
                if (existing == null) {
                    require(log.entryCount(old.agentId, id) == 0) { "Transcript destination already exists" }
                    recovery.save(record)
                }
                if (log.entryCount(old.agentId, id) == 0) log.append(old.agentId, id, SessionEntry.Started(""))
                log.appendAll(old.agentId, id, record.checkpoint)
                recovery.save(record.copy(checkpoint = emptyList()))
                existingBySession[id] = record.copy(checkpoint = emptyList())
                completed += identity
                writeAtomically(receiptFile, ProtocolJson.encodeToString(receiptSerializer, completed.sorted()), private = true)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures += "Legacy record $index: ${e.message}" }
        }
        return failures
    }
}
