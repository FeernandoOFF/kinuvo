package kinuvo.server.execution

import io.github.oshai.kotlinlogging.KotlinLogging
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.QueuedMessage
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SUB_AGENT_TAKEN
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.server.SessionLog
import kinuvo.server.plugin.children
import kinuvo.server.plugin.isDirectory
import kinuvo.server.plugin.isInside
import kinuvo.server.plugin.readTextOrNull
import kinuvo.server.plugin.writeAtomically
import co.touchlab.stately.concurrency.Lock
import co.touchlab.stately.concurrency.withLock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.Path
import kotlin.concurrent.Volatile
import kotlin.uuid.Uuid
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.Serializable

/**
 * A queued message as journalled: what was sent, as which kind of run, under the id clients know it by. [claimed] marks
 * one taken for delivery whose run may not have logged it yet.
 */
@Serializable
data class InboxMessage(val id: String, val params: SendParams, val kind: String, val claimed: Boolean = false)

/**
 * One Session's journalled inbox: its queued messages in order, the Sub-agent results it is still owed as
 * `<child session>:<turn>` keys, and whether a Stop paused it.
 */
@Serializable
data class InboxRecord(val agentId: AgentId, val sessionId: SessionId, val queued: List<InboxMessage> = emptyList(), val children: List<String> = emptyList(), val stopped: Boolean = false) {
    val empty get() = queued.isEmpty() && children.isEmpty()
}

/** A queued message: its journalled form, what clients show, and what was prepared for it while its sender waited. */
class Queued<T>(val message: InboxMessage, val display: QueuedMessage, val payload: T?)

/** Whether [log] settles queued message [id] for good: its run took it, or its failure was recorded. */
fun settled(log: List<SessionEntry>, id: String) =
    admitted(log, id) || log.any { it is SessionEntry.Notice && it.id == "queued-failed:$id" }

/** Whether [log] shows the run of queued message [id] took it: its user message is logged under that run or submission. */
fun admitted(log: List<SessionEntry>, id: String): Boolean {
    var inRun = false
    for (entry in log) when (entry) {
        is SessionEntry.RunStarted -> inRun = entry.runId == id
        is SessionEntry.RunEnded -> inRun = false
        is SessionEntry.UserMessage -> if (entry.submissionId == id || inRun) return true
        else -> Unit
    }
    return false
}

/** The `<child session>:<turn>` keys of the Sub-agent results [log] shows were delivered, by a report or a wait. */
fun reportedChildren(log: List<SessionEntry>): Set<String> =
    log.filterIsInstance<SessionEntry.ToolReport>().flatMap { it.children }.map { "${it.sessionId.value}:${it.turnId ?: it.callId.value}" }.toSet() +
        log.filterIsInstance<SessionEntry.Notice>().filter { it.code == SUB_AGENT_TAKEN }.mapNotNull { it.child }.map { "${it.sessionId.value}:${it.turnId ?: it.callId.value}" }

/** Host-supplied atomic persistence for [RunInbox]es, a sidecar beside each Session rather than its log. */
interface InboxJournal {
    fun load(): List<InboxRecord>
    fun save(record: InboxRecord)
    fun delete(agentId: AgentId, sessionId: SessionId)
    /** Sessions whose record the last [load] couldn't read; their sidecars are left alone. */
    fun rejected(): List<SessionId> = emptyList()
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

    private var rejected = emptyList<SessionId>()

    override fun rejected() = rejected

    override fun load(): List<InboxRecord> {
        val unreadable = mutableListOf<SessionId>()
        return root.children().filter { it.isDirectory() }.flatMap { owner ->
            Path(owner, "sessions").children().filter { it.name.endsWith(".runinbox.json") }.mapNotNull { file ->
                runCatching { ProtocolJson.decodeFromString(InboxRecord.serializer(), requireNotNull(file.readTextOrNull())).also { require(path(it.agentId, it.sessionId) == file) { "Identity mismatch" } } }
                    .onFailure {
                        KotlinLogging.logger("kinuvo.server").error { "Inbox sidecar $file rejected: ${it.message}" }
                        unreadable += SessionId(file.name.removeSuffix(".runinbox.json"))
                    }
                    .getOrNull()
            }
        }.also { rejected = unreadable }
    }

    override fun save(record: InboxRecord) {
        if (record.empty) delete(record.agentId, record.sessionId)
        else writeAtomically(path(record.agentId, record.sessionId), ProtocolJson.encodeToString(InboxRecord.serializer(), record), private = true)
    }

    override fun delete(agentId: AgentId, sessionId: SessionId) { SystemFileSystem.delete(path(agentId, sessionId), mustExist = false) }
}

/**
 * What waits to reach each Session's harness, built-in or external alike: queued messages (FIFO), the one taken for
 * delivery, steering for the run in flight, a pending Sub-agent wake, owed Sub-agent results, and whether delivery is
 * paused. Queued and claimed messages, owed results and a Stop's pause are journalled; steering isn't. Each call is
 * atomic, writes the journal only when its record changed, and rolls a change back if its write fails. Callers
 * serialize compound steps under their own lock.
 *
 * Delivery is at least once and never silently lost: a message leaves the journal only when acked after the Session log
 * shows its run took it, or after its failure was logged. A crash in between leaves it claimed, and [reconcile] requeues
 * it unless the log shows its run took it.
 */
class RunInbox<T, W>(private val journal: InboxJournal) {
    private class Box<T, W>(var agent: AgentId?) {
        val queued = mutableListOf<Queued<T>>()
        val claimed = mutableListOf<Queued<T>>()
        var steering: MutableList<T>? = null
        var wake: W? = null
        val children = linkedSetOf<String>()
        var paused = false
        var stopped = false
        var written: InboxRecord? = null

        /** The journalled state, to put back when its write fails. */
        fun snapshot(): () -> Unit {
            val q = queued.toList(); val c = claimed.toList(); val ch = children.toList(); val p = paused; val st = stopped; val a = agent
            return { queued.clear(); queued += q; claimed.clear(); claimed += c; children.clear(); children += ch; paused = p; stopped = st; agent = a }
        }

        val idle get() = queued.isEmpty() && claimed.isEmpty() && steering == null && wake == null && children.isEmpty() && !paused && !stopped && written?.empty != false
    }
    private val boxes = mutableMapOf<SessionId, Box<T, W>>()
    private val deleted = mutableSetOf<SessionId>()
    /** Sessions whose journal couldn't be restored: their sidecar is kept as it is for someone to look at. */
    private val failed = mutableSetOf<SessionId>()
    private val lock = Lock()
    /** Serializes journalled changes with their writes, so memory never runs ahead of the journal; reads only take [lock]. */
    private val writing = Lock()

    private fun box(agent: AgentId?, session: SessionId) = boxes.getOrPut(session) { Box(agent) }.also { if (agent != null) it.agent = agent }

    private fun Box<T, W>.record(session: SessionId) = agent?.let { InboxRecord(it, session, (claimed + queued).map { q -> q.message.copy(claimed = q in claimed) }, children.toList(), stopped) }

    /**
     * Runs [change] on [session]'s box and journals the record if it changed, outside [lock]. A failed write puts the
     * journalled state back and throws. No-op once the Session is deleted.
     */
    private fun <R> change(agent: AgentId?, session: SessionId, create: Boolean = true, change: Box<T, W>.() -> R): R? = writing.withLock {
        val (box, result, write, undo) = lock.withLock {
            if (session in deleted) return@withLock null
            val box = (if (create) box(agent, session) else boxes[session]) ?: return@withLock null
            val undo = box.snapshot()
            val result = box.change()
            val record = box.record(session)?.takeIf { session !in failed && it != box.written && !(it.empty && box.written == null) }
            Step(box, result, record, undo)
        } ?: return@withLock null
        if (write != null) try {
            if (write.empty) journal.delete(write.agentId, session) else journal.save(write)
        } catch (e: Exception) {
            lock.withLock { undo(); if (box.idle && boxes[session] === box) boxes.remove(session) }
            throw e
        }
        lock.withLock {
            if (write != null) box.written = write
            if (box.idle && boxes[session] === box) boxes.remove(session)
        }
        result
    }

    private data class Step<B, R>(val box: B, val result: R, val write: InboxRecord?, val undo: () -> Unit)

    private fun <R> read(session: SessionId, read: Box<T, W>.() -> R): R? = lock.withLock { boxes[session]?.read() }

    /** Whether [session]'s inbox is gone for good, so nothing should be delivered from it. */
    fun closed(session: SessionId) = lock.withLock { session in deleted }

    /**
     * Keeps [session]'s journal as it is, e.g. one that couldn't be restored: its stored messages are dropped from memory
     * and never delivered, and new queue sends fail until a restart. Wakes, steering and owed results keep working in
     * memory, unjournalled.
     */
    fun quarantine(session: SessionId) { lock.withLock { failed += session; boxes[session]?.let { it.queued.clear(); it.claimed.clear() } } }

    /** Restores [record] as journalled, without writing it; claims stay claimed for the owner to reconcile. */
    fun restore(record: InboxRecord) = writing.withLock { lock.withLock {
        if (record.sessionId in deleted || record.sessionId in failed) return@withLock
        val box = box(record.agentId, record.sessionId)
        record.queued.forEach { m -> (if (m.claimed) box.claimed else box.queued) += Queued(m.copy(claimed = false), QueuedMessage(m.id, m.params.text), null) }
        box.children += record.children
        box.stopped = record.stopped
        box.paused = record.stopped
        box.written = record
    } }

    /** Settles [session]'s journal against its [log]: claims its runs took are acked, the rest queued again under [retry], reported results forgotten. */
    fun reconcile(session: SessionId, log: List<SessionEntry>, retry: (T) -> T = { it }) {
        val reported = reportedChildren(log)
        change(null, session, create = false) {
            val (taken, lost) = claimed.partition { settled(log, it.message.id) }
            claimed.removeAll(taken + lost)
            queued.addAll(0, lost.map { Queued(it.message, it.display, it.payload?.let(retry)) })
            children -= reported
        }
    }

    fun agent(session: SessionId): AgentId? = read(session) { agent }

    fun queued(session: SessionId): List<Queued<T>> = read(session) { queued.toList() }.orEmpty()

    fun hasQueued(session: SessionId) = read(session) { queued.isNotEmpty() } == true

    fun sessions(): List<SessionId> = lock.withLock { boxes.filterValues { it.queued.isNotEmpty() || it.wake != null }.keys.toList() }

    /** Queues [item]; if its journal write fails nothing is queued and this throws, so a client may send it again. */
    fun enqueue(agent: AgentId, session: SessionId, item: Queued<T>) {
        check(lock.withLock { session !in failed }) { "This Session's queue couldn't be restored after a restart; send it as a new turn instead" }
        change(agent, session) { queued += item }
    }

    /** Puts [items] back at the front, in order, e.g. steering a run never took. */
    fun requeue(agent: AgentId, session: SessionId, items: List<Queued<T>>) {
        if (items.isNotEmpty()) change(agent, session) { queued.addAll(0, items) }
    }

    /** Claims the next queued message for delivery, unless delivery is paused; it stays journalled until [ack]ed. */
    fun take(session: SessionId): Queued<T>? = change(null, session, create = false) {
        if (paused) null else queued.removeFirstOrNull()?.also { claimed += it }
    }

    /** Claimed messages not acked yet. */
    fun claims(session: SessionId): List<Queued<T>> = read(session) { claimed.toList() }.orEmpty()

    /** Forgets claimed message [id]: its run took it, or failed it to its client. */
    fun ack(session: SessionId, id: String) { change(null, session, create = false) { claimed.removeAll { it.message.id == id } } }

    /** Returns claimed message [id] to the front of the queue, e.g. when its harness can't take it yet; [retry] renews its payload. */
    fun unclaim(session: SessionId, id: String, retry: (T) -> T = { it }) {
        change(null, session, create = false) {
            claimed.firstOrNull { it.message.id == id }?.let { claimed.remove(it); queued.add(0, Queued(it.message, it.display, it.payload?.let(retry))) }
        }
    }

    fun cancel(session: SessionId, id: String): Boolean = change(null, session, create = false) { queued.removeAll { it.message.id == id } } == true

    /** Opens steering for the run starting in [session]. */
    fun openSteering(agent: AgentId, session: SessionId) { change(agent, session) { steering = mutableListOf() } }

    fun steerable(session: SessionId) = read(session) { steering != null } == true

    /** Adds [item] to the run in flight's steering; false when no run takes steering. */
    fun steer(session: SessionId, item: T): Boolean = read(session) { steering?.add(item) } == true

    /** The steering the run in flight hasn't taken yet, taking it. */
    fun drainSteering(session: SessionId): List<T> = read(session) { steering?.let { it.toList().also { _ -> it.clear() } } }.orEmpty()

    /** Closes steering for the run that ended, returning what it never took. */
    fun closeSteering(session: SessionId): List<T> = change(null, session, create = false) { steering.orEmpty().toList().also { steering = null } }.orEmpty()

    fun offerWake(agent: AgentId, session: SessionId, wake: W) { change(agent, session) { this.wake = wake } }

    fun hasWake(session: SessionId) = read(session) { wake != null } == true

    fun takeWake(session: SessionId): W? = change(null, session, create = false) { wake.also { wake = null } }

    fun settleWake(session: SessionId) { change(null, session, create = false) { wake = null } }

    /** Journals Sub-agent results [session] is owed, by `<child session>:<turn>`. */
    fun owe(agent: AgentId, session: SessionId, children: Collection<String>) {
        if (children.isNotEmpty()) change(agent, session) { this.children += children }
    }

    fun owed(session: SessionId): Set<String> = read(session) { children.toSet() }.orEmpty()

    /** Forgets Sub-agent results [session] was given, by a wake or by waiting for them. */
    fun delivered(session: SessionId, children: Collection<String>) {
        if (children.isNotEmpty()) change(null, session, create = false) { this.children -= children.toSet() }
    }

    /** Pauses delivery; a [durable] pause, from a Stop, survives a restart. */
    fun pause(agent: AgentId?, session: SessionId, durable: Boolean = false) { change(agent, session) { paused = true; if (durable) stopped = true } }

    fun resume(session: SessionId) { change(null, session, create = false) { paused = false; stopped = false } }

    fun paused(session: SessionId) = read(session) { paused } == true

    /** Forgets [session]'s inbox and its journal for good, e.g. when the Session is deleted. */
    fun forget(agent: AgentId, session: SessionId) {
        writing.withLock {
            lock.withLock { boxes.remove(session); failed -= session; deleted += session }
            journal.delete(agent, session)
        }
    }
}

/**
 * Records in [session]'s log, before its claim is acked, that queued message [id] failed for good: a Notice that
 * survives a restart and a RunError for its client. Throws if the Notice couldn't be saved, so the claim stays.
 */
internal suspend fun SessionLog.queuedFailed(agent: AgentId, session: SessionId, id: String, reason: String, published: Boolean = false) {
    append(agent, session, SessionEntry.Notice("queued-failed:$id", "queued_message_failed", "A queued message couldn't be delivered: $reason"))
    if (!published) publish(agent, session, AgentEvent.RunError(RunId(id), reason))
}

/** How a pump retries delivery that keeps failing: doubling from [first] to [cap], then every [slow] after [failures] in a row. */
internal data class DeliveryRetry(val first: Long = 1_000, val cap: Long = 30_000, val slow: Long = 300_000, val failures: Int = 8)

/** One pump's retry state under [retry]; a [kick], e.g. a new send or a run's end, cuts the current wait short. */
internal class Backoff(private val retry: DeliveryRetry) {
    var delay = 0L; private set
    private var failed = 0
    private var warned = false
    @Volatile private var kicked = CompletableDeferred<Unit>()
    val slow get() = failed > retry.failures

    /** Counts a failure; returns whether to warn the Session that delivery slowed down, once, and never for a [veto]. */
    fun failed(veto: Boolean): Boolean {
        failed++
        delay = if (slow) retry.slow else (delay * 2).coerceIn(retry.first, retry.cap)
        return (slow && !veto && !warned).also { if (it) warned = true }
    }

    /** Resets after a delivery step went through; returns whether it was retrying slowly. */
    fun reset(): Boolean = slow.also { delay = 0; failed = 0; warned = false }

    /** Waits out [delay], or less if kicked. */
    suspend fun await() {
        if (delay > 0) withTimeoutOrNull(delay) { kicked.await() }
        kicked = CompletableDeferred()
    }

    fun kick() { kicked.complete(Unit) }
}

/** An observer vetoed a queued message's run, e.g. its parent was stopped; it stays queued. */
internal class VetoedRun(cause: Throwable) : IllegalStateException("Run vetoed", cause)

/** Tells [session] once that its queued messages wait on retries every few minutes, since delivering them keeps failing. */
internal suspend fun SessionLog.deliveryStalled(agent: AgentId, session: SessionId, error: Exception) {
    append(agent, session, SessionEntry.Notice("inbox-stalled-${Uuid.random()}", "warning",
        "Queued messages couldn't be delivered (${error.message ?: error::class.simpleName}); retrying every few minutes."))
}
