package kinuvo.server.store

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.routine.RoutineRef
import kinuvo.protocol.session.HistoryRangePage
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionOrder
import kinuvo.protocol.session.withWrittenAt
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.storage.SessionProjection
import kinuvo.sources.Sources
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.format.char
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** Sessions in the Server's database: the log, its tombstones and summaries. Deleting a hidden Session also deletes its copies in [archives]. */
class RoomSessions(
    private val database: KinuvoDatabase,
    private val sources: Sources,
    private val archives: List<(AgentId, SessionId) -> Unit> = emptyList(),
) : Sessions {
    private val log get() = database.sessions
    private fun clock() = sources.clock.now().toEpochMilliseconds()

    override suspend fun sessions(agentId: AgentId): List<SessionInfo> {
        validateOwnerId(agentId)
        return log.summaries(agentId).sortedByDescending { it.sessionId.value }.mapIndexed { index, summary ->
            info(agentId, summary.sessionId, summary.projection).let { if (it.createdAt == null) it.copy(legacyOrder = index.toLong()) else it }
        }.sortedWith(SessionOrder)
    }

    override suspend fun session(agentId: AgentId, sessionId: SessionId): SessionInfo = info(agentId, sessionId, projection(agentId, sessionId))

    override suspend fun sessionDetails(agentId: AgentId, sessionId: SessionId) = projection(agentId, sessionId).details

    override suspend fun entryCount(agentId: AgentId, sessionId: SessionId) = projection(agentId, sessionId).entries

    override suspend fun createSession(agentId: AgentId, instructions: String, routine: RoutineRef?): SessionInfo {
        validateOwnerId(agentId)
        val now = Instant.fromEpochMilliseconds(clock()).toLocalDateTime(sources.timeZone())
        val prefix = ID_FORMAT.format(now) + "-"
        val started = listOf(SessionEntry.Started(instructions, routine, writtenAt = clock()))
        val id = generateSequence { SessionId(prefix + sources.random.nextInt(0x1000, 0xffff).toString(16)) }.first { log.create(agentId, it, started) }
        return SessionInfo(id, agentId, routine?.name ?: NEW_TITLE, routine = routine, createdAt = createdAt(id))
    }

    override suspend fun append(agentId: AgentId, sessionId: SessionId, entry: SessionEntry) {
        validateIds(agentId, sessionId)
        log.append(agentId, sessionId, listOf(entry.withWrittenAt(entry.writtenAt ?: clock())))
    }

    override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> {
        validateIds(agentId, sessionId)
        return log.append(agentId, sessionId, entries.map { it.withWrittenAt(it.writtenAt ?: clock()) }, reconcile = true)
    }

    override suspend fun committedEntries(agentId: AgentId, sessionId: SessionId, after: Int, cutoff: Int, limit: Int): HistoryRangePage {
        validate(agentId, sessionId)
        return log.range(sessionId, after, cutoff, limit)
    }

    override suspend fun entries(agentId: AgentId, sessionId: SessionId): List<SessionEntry> {
        validate(agentId, sessionId)
        return log.entries(sessionId)
    }

    override suspend fun deleteSession(agentId: AgentId, sessionId: SessionId) {
        validateIds(agentId, sessionId)
        if (log.summary(sessionId)?.projection?.details?.hidden == true) archives.forEach { it(agentId, sessionId) }
        log.delete(agentId, sessionId)
    }

    override suspend fun tombstone(agentId: AgentId, sessionId: SessionId, positions: Set<Int>, at: Long) {
        validateIds(agentId, sessionId)
        log.discard(agentId, sessionId, positions, at)
    }

    private suspend fun projection(agentId: AgentId, sessionId: SessionId): SessionProjection {
        validate(agentId, sessionId)
        return log.summary(sessionId)?.projection ?: SessionProjection()
    }

    private fun validateIds(agentId: AgentId, sessionId: SessionId) {
        validateOwnerId(agentId)
        validateSessionId(sessionId)
    }

    private suspend fun validate(agentId: AgentId, sessionId: SessionId) {
        validateIds(agentId, sessionId)
        require(log.summary(sessionId)?.agentId.let { it == null || it == agentId }) { "Session belongs to another owner" }
    }

    private fun info(agentId: AgentId, sessionId: SessionId, d: SessionProjection) =
        SessionInfo(sessionId, agentId, d.details.title ?: d.routine?.name ?: d.title ?: NEW_TITLE, routine = d.routine, settings = d.settings,
            answered = d.answered, task = d.task, favorite = d.details.favorite, createdAt = createdAt(sessionId), parent = d.details.parent, hidden = d.details.hidden,
            workflow = d.details.workflow, teamId = d.details.teamId, settled = d.details.settled, unread = d.details.unread)

    private fun createdAt(sessionId: SessionId): Long? {
        if (!NATIVE_SESSION_ID.matches(sessionId.value)) return null
        return runCatching {
            LocalDateTime.parse(sessionId.value.take(15), ID_FORMAT).toInstant(sources.timeZone()).toEpochMilliseconds()
        }.getOrNull()
    }

    companion object {
        const val NEW_TITLE = "New session"
        internal val ID_FORMAT = LocalDateTime.Format {
            year(); monthNumber(); day(); char('-'); hour(); minute(); second()
        }
        private val NATIVE_SESSION_ID = Regex("[0-9]{8}-[0-9]{6}-[0-9a-f]{4}")
    }
}
