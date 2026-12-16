package kinuvo.server.storage

import androidx.room.deferredTransaction
import androidx.room.useReaderConnection
import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.HistoryRangePage
import kinuvo.protocol.session.SessionEntryModule
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.session.identity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class SessionSummary(val agentId: AgentId, val sessionId: SessionId, val projection: SessionProjection)

/** A Session read from a legacy store; [entries] keep their positions. */
class ImportedSession(val agentId: AgentId, val sessionId: SessionId, val entries: List<SessionEntry>)

/**
 * The Session log: entries appended in per-Session order, discards recorded as tombstones, and the summary projection
 * maintained in each write's transaction. Discarded entries read back as [SessionEntry.Discarded] at their positions, so
 * positions stay dense for clients and the payloads never leave storage.
 */
class SessionLogStore internal constructor(private val room: KinuvoRoomDatabase) {
    private val log = room.sessionLog()
    private val summaries = room.sessionSummary()
    private val receipts = room.importReceipt()
    private val json = Json { ignoreUnknownKeys = true; serializersModule = SessionEntryModule }

    private suspend fun <R> write(block: suspend () -> R): R = room.useWriterConnection { it.immediateTransaction { block() } }

    suspend fun summary(sessionId: SessionId): SessionSummary? = summaries.get(sessionId.value)?.toSummary()

    suspend fun summaries(agentId: AgentId): List<SessionSummary> = summaries.forAgent(agentId.value).map { it.toSummary() }

    suspend fun entries(sessionId: SessionId): List<SessionEntry> = entriesOf(log.withTombstones(sessionId.value))

    /** One consistent read of positions, tombstones and attribution. */
    suspend fun range(sessionId: SessionId, after: Int = 0, cutoff: Int = Int.MAX_VALUE, limit: Int = Int.MAX_VALUE): HistoryRangePage =
        room.useReaderConnection { it.deferredTransaction {
            val tombstones = log.tombstones(sessionId.value)
            val discarded = discarded(tombstones)
            val rows = log.range(sessionId.value, after, cutoff, limit)
            HistoryRangePage(rows.map { row ->
                SessionChange.Entry(row.seq.toInt(), discarded[row.seq]?.let { SessionEntry.Discarded(it) } ?: decode(row), row.runId)
            }, rows.lastOrNull()?.seq?.toInt()?.plus(1) ?: after, tombstones.maxOfOrNull { it.gseq })
        } }

    /**
     * Appends [entries] to [sessionId], creating it for [agentId] when it is new. With [reconcile], entries whose identity is already
     * live are skipped, and a different entry under a live identity throws [SessionCommitConflict]. Returns what was saved.
     */
    suspend fun append(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>, reconcile: Boolean = false): List<SessionEntry> = write {
        val summary = owned(agentId, sessionId)
        val added = if (reconcile) missingEntries(saved(sessionId, entries), entries) else entries
        if (added.isNotEmpty()) {
            val base = log.positions(sessionId.value)
            log.append(rows(sessionId, base, added, log.boundary(sessionId.value)?.takeIf { it.type == "run_started" }?.runId))
            summaries.put(summaryRow(agentId, sessionId, added.fold(summary?.projection ?: SessionProjection()) { projection, entry -> projection + entry }))
        }
        added
    }

    /** Creates [sessionId] for [agentId] with [entries] in one transaction; false, writing nothing, when the id is already taken. */
    suspend fun create(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): Boolean = write {
        if (summary(sessionId) != null) return@write false
        log.append(rows(sessionId, 0, entries))
        summaries.put(summaryRow(agentId, sessionId, entries.fold(SessionProjection()) { projection, entry -> projection + entry }))
        true
    }

    /** Discards the entries at [positions] with one tombstone and recomputes the Session's projection from what remains. */
    suspend fun discard(agentId: AgentId, sessionId: SessionId, positions: Set<Int>, at: Long) = write {
        owned(agentId, sessionId) ?: return@write
        val rows = log.withTombstones(sessionId.value)
        val already = discarded(rows).keys
        val live = rows.filter { it.seq >= 0 && it.seq !in already && it.type != DISCARDED }.mapTo(mutableSetOf()) { it.seq }
        val dropped = positions.map { it.toLong() }.filter { it in live }.sorted()
        if (dropped.isEmpty()) return@write
        log.append(SessionLogRow(sessionId = sessionId.value, seq = log.nextTombstone(sessionId.value), type = TOMBSTONE, protocolId = null, runId = null,
            body = JsonObject(mapOf("discarded" to JsonArray(dropped.map(::JsonPrimitive)), "at" to JsonPrimitive(at))).toString()))
        summaries.put(summaryRow(agentId, sessionId, SessionProjection.of(entriesOf(log.withTombstones(sessionId.value)))))
    }

    /** Deletes the Session's rows, projection, inbox, execution binding and submission receipts at once. */
    suspend fun delete(agentId: AgentId, sessionId: SessionId) = write {
        owned(agentId, sessionId) ?: return@write
        log.delete(sessionId.value)
        summaries.delete(sessionId.value)
        room.inboxRecord().delete(sessionId.value)
        room.executionBinding().delete(sessionId.value)
        room.submissionReceipt().delete(sessionId.value)
        room.executionGrant().deleteSession(sessionId.value)
    }

    /** Drops the payloads of entries discarded before [before], keeping their position, type and identity; returns how many. */
    suspend fun purge(before: Long): Int = write {
        var purged = 0
        for (tombstone in log.allTombstones()) {
            val (positions, at) = tombstone.discards()
            if (at < before) positions.chunked(PURGE_CHUNK).forEach { purged += log.purge(tombstone.sessionId, it) }
        }
        purged
    }

    /** The projection [sessionId]'s log yields from scratch. */
    suspend fun rebuilt(sessionId: SessionId): SessionProjection = SessionProjection.of(entries(sessionId))

    /** Recomputes every projection from the log, keeping each Session's owner. */
    suspend fun rebuild() = write {
        for (row in summaries.all()) summaries.put(summaryRow(AgentId(row.agentId), SessionId(row.sessionId), SessionProjection.of(entriesOf(log.withTombstones(row.sessionId)))))
    }

    suspend fun imported(store: String): Boolean = receipts.get(store) != null

    /** Writes every Session of [sessions] and the receipt for [store] in one transaction; null when [store] was already imported. */
    suspend fun import(store: String, at: Long, sessions: Sequence<ImportedSession>): Long? = write {
        if (receipts.get(store) != null) return@write null
        var total = 0L
        for (session in sessions) {
            check(summaries.get(session.sessionId.value) == null) { "Session '${session.sessionId.value}' already exists" }
            rows(session.sessionId, 0, session.entries).chunked(IMPORT_CHUNK).forEach { log.append(it) }
            summaries.put(summaryRow(session.agentId, session.sessionId, SessionProjection.of(session.entries)))
            total += session.entries.size
        }
        receipts.put(ImportReceiptRow(store, at, total))
        total
    }

    internal suspend fun rows(sessionId: SessionId): List<SessionLogRow> = log.withTombstones(sessionId.value)

    private suspend fun owned(agentId: AgentId, sessionId: SessionId): SessionSummary? =
        summary(sessionId)?.also { require(it.agentId == agentId) { "Session belongs to another owner" } }

    private suspend fun saved(sessionId: SessionId, incoming: List<SessionEntry>): List<SessionEntry> {
        val ids = incoming.mapNotNull { it.identity()?.id }.distinct()
        if (ids.isEmpty()) return emptyList()
        val discarded = discarded(log.tombstones(sessionId.value)).keys
        return ids.chunked(IN_CHUNK).flatMap { log.byProtocolId(sessionId.value, it) }
            .filter { it.seq !in discarded && it.type != DISCARDED }.map(::decode)
    }

    private fun rows(sessionId: SessionId, base: Int, entries: List<SessionEntry>, initialRun: String? = null): List<SessionLogRow> {
        var run = initialRun
        return entries.mapIndexed { index, entry ->
            if (entry is SessionEntry.RunStarted) run = entry.runId
            row(sessionId, base + index.toLong(), entry, entry.runId() ?: run).also {
                if (entry is SessionEntry.RunEnded) run = null
            }
        }
    }

    private fun row(sessionId: SessionId, seq: Long, entry: SessionEntry, runId: String?): SessionLogRow {
        val element = json.encodeToJsonElement(SessionEntry.serializer(), entry).jsonObject
        return SessionLogRow(sessionId = sessionId.value, seq = seq, type = element.getValue("type").jsonPrimitive.content,
            protocolId = entry.identity()?.id, runId = runId, body = element.toString())
    }

    private fun decode(row: SessionLogRow): SessionEntry = json.decodeFromString(SessionEntry.serializer(), checkNotNull(row.body) { "Purged entry read as live" })

    private fun entriesOf(rows: List<SessionLogRow>): List<SessionEntry> {
        val discarded = discarded(rows)
        return rows.filter { it.seq >= 0 }.map { row -> discarded[row.seq]?.let { SessionEntry.Discarded(it) } ?: decode(row) }
    }

    private fun discarded(rows: List<SessionLogRow>): Map<Long, Long> = buildMap {
        for (row in rows) if (row.seq < 0) row.discards().let { (positions, at) -> positions.forEach { put(it, at) } }
    }

    private fun SessionLogRow.discards(): Pair<List<Long>, Long> {
        val body = json.parseToJsonElement(checkNotNull(body)).jsonObject
        return body.getValue("discarded").jsonArray.map { it.jsonPrimitive.long } to body.getValue("at").jsonPrimitive.long
    }

    private fun SessionEntry.runId() = when (this) {
        is SessionEntry.RunStarted -> runId
        is SessionEntry.RunEnded -> runId
        else -> null
    }

    private fun summaryRow(agentId: AgentId, sessionId: SessionId, projection: SessionProjection) = SessionSummaryRow(
        sessionId.value, agentId.value, projection.title, projection.task, projection.answered,
        projection.routine?.let { json.encodeToString(RoutineRef.serializer(), it) },
        json.encodeToString(SessionSettings.serializer(), projection.settings),
        json.encodeToString(SessionEntry.Details.serializer(), projection.details), projection.entries,
    )

    private fun SessionSummaryRow.toSummary() = SessionSummary(AgentId(agentId), SessionId(sessionId), SessionProjection(
        routine?.let { json.decodeFromString(RoutineRef.serializer(), it) },
        json.decodeFromString(SessionSettings.serializer(), settings), title, task, answered,
        json.decodeFromString(SessionEntry.Details.serializer(), details), entries,
    ))

    private companion object {
        const val TOMBSTONE = "tombstone"
        const val DISCARDED = "discarded"
        const val IMPORT_CHUNK = 500
        const val PURGE_CHUNK = 500
        const val IN_CHUNK = 500
    }
}
