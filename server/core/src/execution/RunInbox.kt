package kinuvo.server.execution

import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.QueuedMessage
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionId
import kinuvo.server.plugin.children
import kinuvo.server.plugin.isDirectory
import kinuvo.server.plugin.isInside
import kinuvo.server.plugin.readTextOrNull
import kinuvo.server.plugin.writeAtomically
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.Serializable

/** A queued message as journalled: what was sent, as which kind of run, under the id clients know it by. */
@Serializable
data class InboxMessage(val id: String, val params: SendParams, val kind: String)

/**
 * One Session's journalled inbox: its queued messages in order, and the Sub-agent results it hasn't been given yet, as
 * `<child session>:<turn>` keys, so a restart re-wakes it for those alone.
 */
@Serializable
data class InboxRecord(val agentId: AgentId, val sessionId: SessionId, val queued: List<InboxMessage> = emptyList(), val children: List<String> = emptyList())

/** Host-supplied atomic persistence for [RunInbox]es, a sidecar beside each Session rather than its log. */
interface InboxJournal {
    fun load(): List<InboxRecord>
    fun save(record: InboxRecord)
    fun delete(agentId: AgentId, sessionId: SessionId)
}

class MemoryInboxJournal : InboxJournal {
    private val records = mutableMapOf<SessionId, InboxRecord>()
    override fun load() = records.values.toList()
    override fun save(record: InboxRecord) { records[record.sessionId] = record }
    override fun delete(agentId: AgentId, sessionId: SessionId) { records.remove(sessionId) }
}

/** Journals each Session's inbox in `agents/<agent>/sessions/<session>.runinbox.json` under [home]. */
class FileInboxJournal(private val home: Path) : InboxJournal {
    private val root get() = Path(home, "agents")

    private fun path(agentId: AgentId, sessionId: SessionId): Path {
        require(Regex("[A-Za-z0-9_-]{1,128}").matches(agentId.value)) { "Invalid Agent ID" }
        require(Regex("[A-Za-z0-9_-]{1,128}").matches(sessionId.value)) { "Invalid Session ID" }
        return Path(root, agentId.value, "sessions", "$sessionId.runinbox.json").also { require(isInside(root, it)) { "Inbox path escapes storage" } }
    }

    override fun load(): List<InboxRecord> = root.children().filter { it.isDirectory() }.flatMap { owner ->
        Path(owner, "sessions").children().filter { it.name.endsWith(".runinbox.json") }.mapNotNull { file ->
            runCatching { ProtocolJson.decodeFromString(InboxRecord.serializer(), requireNotNull(file.readTextOrNull())) }
                .onFailure { KotlinLogging.logger("kinuvo.server").error { "Inbox sidecar $file rejected: ${it.message}" } }
                .getOrNull()?.takeIf { path(it.agentId, it.sessionId) == file }
        }
    }

    override fun save(record: InboxRecord) {
        if (record.queued.isEmpty() && record.children.isEmpty()) delete(record.agentId, record.sessionId)
        else writeAtomically(path(record.agentId, record.sessionId), ProtocolJson.encodeToString(InboxRecord.serializer(), record), private = true)
    }

    override fun delete(agentId: AgentId, sessionId: SessionId) { SystemFileSystem.delete(path(agentId, sessionId), mustExist = false) }
}

/**
 * What waits to reach each Session's harness, built-in or external alike: queued messages (FIFO), steering for the run
 * in flight, a pending Sub-agent wake, and whether a stop paused delivery. Queued messages and undelivered Sub-agent
 * results are journalled so they survive a restart; steering and pauses are not. Each call is atomic; callers serialize
 * compound steps under their own delivery lock.
 */
class RunInbox<T, W>(private val journal: InboxJournal, private val durable: (T) -> InboxMessage?) {
    private class Box<T, W>(var agent: AgentId?) {
        val queued = mutableListOf<T>()
        var steering: MutableList<T>? = null
        var wake: W? = null
        val children = linkedSetOf<String>()
        var paused = false
    }
    private val boxes = mutableMapOf<SessionId, Box<T, W>>()
    private val lock = Lock()

    private fun box(agent: AgentId?, session: SessionId) = boxes.getOrPut(session) { Box(agent) }.also { if (agent != null) it.agent = agent }

    private fun persist(session: SessionId) {
        val box = boxes[session] ?: return
        val agent = box.agent ?: return
        journal.save(InboxRecord(agent, session, box.queued.mapNotNull(durable), box.children.toList()))
        if (box.queued.isEmpty() && box.steering == null && box.wake == null && box.children.isEmpty() && !box.paused) boxes.remove(session)
    }

    fun agent(session: SessionId): AgentId? = lock.withLock { boxes[session]?.agent }

    fun queued(session: SessionId): List<T> = lock.withLock { boxes[session]?.queued.orEmpty().toList() }

    fun hasQueued(session: SessionId) = lock.withLock { boxes[session]?.queued.orEmpty().isNotEmpty() }

    fun enqueue(agent: AgentId, session: SessionId, item: T) = lock.withLock { box(agent, session).queued += item; persist(session) }

    /** Puts [items] back at the front, in order, e.g. steering a run never took. */
    fun requeue(agent: AgentId, session: SessionId, items: List<T>) = lock.withLock {
        if (items.isEmpty()) return
        box(agent, session).queued.addAll(0, items); persist(session)
    }

    /** The next queued message, unless delivery is paused. */
    fun take(session: SessionId): T? = lock.withLock {
        val box = boxes[session]?.takeUnless { it.paused } ?: return null
        return box.queued.removeFirstOrNull()?.also { persist(session) }
    }

    fun cancel(session: SessionId, match: (T) -> Boolean): Boolean = lock.withLock {
        val removed = boxes[session]?.queued?.removeAll(match) == true
        if (removed) persist(session)
        return removed
    }

    /** Opens steering for the run starting in [session]. */
    fun openSteering(agent: AgentId, session: SessionId) = lock.withLock { box(agent, session).steering = mutableListOf() }

    fun steerable(session: SessionId) = lock.withLock { boxes[session]?.steering != null }

    /** Adds [item] to the run in flight's steering; false when no run takes steering. */
    fun steer(session: SessionId, item: T): Boolean = lock.withLock { boxes[session]?.steering?.add(item) == true }

    /** The steering the run in flight hasn't taken yet, taking it. */
    fun drainSteering(session: SessionId): List<T> = lock.withLock { boxes[session]?.steering?.let { it.toList().also { _ -> it.clear() } }.orEmpty() }

    /** Closes steering for the run that ended, returning what it never took. */
    fun closeSteering(session: SessionId): List<T> = lock.withLock { boxes[session]?.let { box -> box.steering.orEmpty().toList().also { box.steering = null; persist(session) } }.orEmpty() }

    fun offerWake(agent: AgentId, session: SessionId, wake: W) = lock.withLock { box(agent, session).wake = wake }

    fun hasWake(session: SessionId) = lock.withLock { boxes[session]?.wake != null }

    fun takeWake(session: SessionId): W? = lock.withLock { boxes[session]?.let { box -> box.wake.also { box.wake = null } } }

    fun settleWake(session: SessionId) = lock.withLock { boxes[session]?.wake = null }

    /** Journals Sub-agent results [session] is owed, by `<child session>:<turn>`. */
    fun owe(agent: AgentId, session: SessionId, children: Collection<String>) = lock.withLock {
        if (children.isEmpty()) return
        if (box(agent, session).children.addAll(children)) persist(session)
    }

    /** Forgets Sub-agent results [session] was given, by a wake or by waiting for them. */
    fun delivered(session: SessionId, children: Collection<String>) = lock.withLock {
        if (boxes[session]?.children?.removeAll(children.toSet()) == true) persist(session)
    }

    fun pause(agent: AgentId?, session: SessionId) = lock.withLock { box(agent, session).paused = true }

    fun resume(session: SessionId) = lock.withLock { boxes[session]?.paused = false }

    fun paused(session: SessionId) = lock.withLock { boxes[session]?.paused == true }

    /** Forgets [session]'s inbox and its journal, e.g. when the Session is deleted. */
    fun forget(agent: AgentId, session: SessionId) = lock.withLock {
        boxes.remove(session)
        journal.delete(agent, session)
    }
}
