package kinuvo.server

import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The open interactions of each Session run, answered together: an answer is staged and shown to every Device, and the
 * waiting work is released only once every open interaction has one. One claim under [lock] settles each batch of
 * answers and each [settle]ment, so an answer, a timeout and a duplicate can't both win.
 */
class InteractionSets(private val log: SessionLog, dispatcher: CoroutineDispatcher) {
    private class Staged(val answer: RespondParams, val release: suspend (RespondParams) -> Boolean)

    private val lock = Mutex()
    private val staged = LinkedHashMap<InteractionId, Staged>()
    private val claimed = mutableMapOf<InteractionId, SessionId?>()
    private val stopped = mutableMapOf<SessionId, MutableSet<InteractionId>>()

    init {
        log.onInteractionResolved = { session, id -> resolved(session, id) }
    }

    /** Releases each claimed batch, so a responder that goes away can't interrupt it, and one a resolution completed outside the publisher, which may hold the lock of the very work being released. */
    internal var scope = CoroutineScope(SupervisorJob() + dispatcher)

    /**
     * Stages [answer]; [release] hands it to the waiting work. False when it is a duplicate, late or unknown. Without a
     * [grouped] run parked on the set, e.g. for a Workflow Approval, the answer is released at once.
     */
    suspend fun respond(answer: RespondParams, grouped: Boolean, release: suspend (RespondParams) -> Boolean): Boolean {
        val session = answer.sessionId
        val batch = withContext(NonCancellable) {
            lock.withLock {
                if (unclaimed(session).none { it.id == answer.requestId }) return@withLock null
                if (answer.requestId in stopped[session].orEmpty()) return@withLock null
                if (answer.requestId in staged) return@withLock null
                if (!grouped) { claimed[answer.requestId] = session; return@withLock emptyList() }
                staged[answer.requestId] = Staged(answer, release)
                log.staged(session, answer.requestId)
                claimCovered(session)
            }
        } ?: return false
        if (!grouped) {
            val staged = Staged(answer, release)
            val ok = try { release(answer) } catch (e: Throwable) { unclaim(listOf(staged)); throw e }
            if (!ok) unclaim(listOf(staged))
            return ok
        }
        if (batch.isEmpty()) return true
        return scope.async { releaseAll(batch, answer.requestId) }.await()
    }

    /** Validates outside the interaction lock, then claims only if the complete set is unchanged. */
    suspend fun respondBatch(session: SessionId, answers: List<RespondParams>, validate: suspend (List<PendingInteraction>) -> Unit, release: suspend (RespondParams) -> Boolean): Boolean {
        val ids = answers.map { it.requestId }
        fun eligible(open: List<PendingInteraction>) = ids.isNotEmpty() && ids.size == ids.toSet().size &&
            ids.toSet() == open.map { it.id }.toSet() && ids.none { it in staged || it in stopped[session].orEmpty() }
        val open = lock.withLock { unclaimed(session).takeIf(::eligible) } ?: return false
        // Broker callbacks take this lock; never take a broker lock while holding it.
        validate(open)
        val batch = withContext(NonCancellable) {
            lock.withLock {
                val current = unclaimed(session)
                if (current != open || !eligible(current)) return@withLock null
                answers.map { Staged(it, release) }.also { batch ->
                    batch.forEach { claimed[it.answer.requestId] = session }
                }
            }
        } ?: return false
        return scope.async { releaseAll(batch, null) }.await()
    }

    /** Runs [action] to settle [id] without an answer, e.g. a timeout; false when an answer is staged or [action] lost the race. */
    suspend fun settle(id: InteractionId, action: () -> Boolean): Boolean = lock.withLock {
        if (id in staged || id in claimed || !action()) return@withLock false
        claimed[id] = null // The resolution publishes its Session later.
        true
    }

    /** Whether [sessionId] has an interaction that nobody has settled yet. */
    suspend fun open(sessionId: SessionId): Boolean = log.open(sessionId).isNotEmpty()

    suspend fun awaitClear(sessionId: SessionId) {
        while (true) {
            val version = log.interactionsChanged.value
            if (!open(sessionId)) return
            log.interactionsChanged.first { it != version }
        }
    }

    /**
     * Drops answers waiting on siblings, e.g. when the run is stopped and its work is cancelled instead. Interactions open
     * now can no longer be answered or released, so a final answer racing the Stop can't release work after it.
     */
    suspend fun stop(sessionId: SessionId) {
        lock.withLock {
            staged.values.removeAll { it.answer.sessionId == sessionId }
            val open = unclaimed(sessionId).mapTo(mutableSetOf()) { it.id }
            if (open.isNotEmpty()) stopped[sessionId] = open
        }
        log.stopping(sessionId)
    }

    private suspend fun resolved(session: SessionId, id: InteractionId) {
        val batch = lock.withLock {
            staged -= id
            claimed -= id
            claimCovered(session)
        }
        if (batch.isNotEmpty()) scope.launch { try { releaseAll(batch, null) } catch (_: Exception) {} }
    }

    private suspend fun unclaimed(session: SessionId): List<PendingInteraction> {
        val all = log.open(session)
        val ids = all.mapTo(mutableSetOf()) { it.id }
        claimed.entries.removeAll { it.value == session && it.key !in ids }
        stopped[session]?.let { it.retainAll(ids); if (it.isEmpty()) stopped -= session }
        staged.values.removeAll { it.answer.sessionId == session && it.answer.requestId !in ids }
        return all.filter { it.id !in claimed }
    }

    private suspend fun claimCovered(session: SessionId): List<Staged> {
        val open = unclaimed(session)
        val blocked = stopped[session].orEmpty()
        if (open.isEmpty() || open.any { it.id !in staged || it.id in blocked }) return emptyList()
        return open.map { requireNotNull(staged.remove(it.id)) }.also { batch -> batch.forEach { claimed[it.answer.requestId] = session } }
    }

    private suspend fun releaseAll(batch: List<Staged>, own: InteractionId?): Boolean {
        var failure: Exception? = null
        var released = true
        for ((index, item) in batch.withIndex()) {
            val ok = try { item.release(item.answer) }
            catch (e: CancellationException) { unclaim(batch.drop(index)); throw e }
            catch (e: Exception) {
                if (failure == null) failure = e
                false
            }
            if (!ok) {
                unclaim(listOf(item))
                if (own == null || item.answer.requestId == own) released = false
            }
        }
        failure?.let { throw it }
        return released
    }

    private suspend fun unclaim(items: List<Staged>) = withContext(NonCancellable) {
        lock.withLock {
            items.forEach { claimed -= it.answer.requestId }
            items.forEach { log.unstaged(it.answer.sessionId, it.answer.requestId) }
        }
    }
}
