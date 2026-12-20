package kinuvo.server.execution

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.protocol.agent.AgentError
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.*
import kinuvo.server.AgentRuntime
import kinuvo.server.Runs
import kinuvo.server.storage.SubmissionReceipt
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

/** What a harness's [SendPreparation] made of a send: the Session it targets and the run or queued message it would become. */
internal interface Prepared {
    val session: SessionId
    val agent: AgentId
    val runId: RunId
    val text: String
    val activation: SessionEntry.Activation?
}

/** Commits a send's journal write, e.g. with its receipt. */
internal typealias SendAdmit = suspend (SendResult, suspend () -> Unit) -> Unit

/**
 * What differs per harness in a send: its lock scope, what it checks and stages, and how it starts a run or queues behind one.
 * [SendPath] orders the rest, so every harness sends the same way.
 */
internal interface SendPreparation<P : Prepared> {
    /** Whether a Turn sent to a Session with a run in flight steers it, and a Turn waiting on an open interrupt queues. */
    val steers: Boolean get() = false

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun before(p: SendParams) {}

    /** Runs [block] under the lock a send of [p] holds. */
    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun guarded(p: SendParams, block: suspend () -> SendResult?): SendResult?

    /** The result of [sent] again, once it was already accepted under [receipt]. */
    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun replay(receipt: SubmissionReceipt, sent: SendParams): SendResult

    /** Starts [p] without a Session to order it in, when it needs none. */
    suspend fun direct(p: SendParams, admit: SendAdmit): SendResult? = null

    /** Checks and stages [p]; null when it is not to be sent. [fresh] gives the submission it carries, replaced if its id was used already. */
    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun prepare(p: SendParams, fresh: suspend (SessionId?) -> String?): P?

    suspend fun used(p: SendParams, session: SessionId, submission: String): Boolean

    fun lifts(p: SendParams) = p.delivery != SendDelivery.Queue

    suspend fun <T> laned(session: SessionId, block: suspend () -> T): T = block()

    suspend fun ready(prepared: P, p: SendParams) {}

    fun stops(prepared: P): Long? = null

    fun unblock(session: SessionId) {}

    fun queued(prepared: P): Queued<Pending>

    fun pump(session: SessionId)

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun steer(prepared: P) {}

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun start(prepared: P, stops: Long?, admit: SendAdmit): SendResult
}

/** Sends to any Agent's Session: [SendPreparation] hooks supply what is harness-specific, the order lives here. */
internal class SendPath(private val harness: AgentRuntime, private val runs: Runs) {
    private val receipts = harness.submissionReceipts

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    suspend fun <P : Prepared> send(hook: SendPreparation<P>, sent: SendParams, p: SendParams, admit: SendAdmit): SendResult? {
        hook.before(p)
        return hook.guarded(p) { deliver(hook, sent, p, admit) }
    }

    context(_: Raise<AgentError>, _: Raise<SessionError>)
    private suspend fun <P : Prepared> deliver(hook: SendPreparation<P>, sent: SendParams, p: SendParams, admit: SendAdmit): SendResult? {
        receipts.get(sent)?.let { return hook.replay(it, sent) }
        if (p.requireNoInterrupts && p.sessionId?.let { harness.interactions.open(it) } == true)
            raise(SessionError.Conflict("Answer the open interrupts with resume"))
        hook.direct(p, admit)?.let { return it }
        val prepared = hook.prepare(p) { session ->
            p.submissionId?.let { id -> if (session != null && hook.used(p, session, id)) Uuid.random().toString() else id }
        } ?: return null
        val session = prepared.session
        val inbox = runs.runner(session).inbox
        fun result(queued: Boolean) = SendResult(session, prepared.runId, prepared.text, prepared.activation, queued)
        if (hook.steers && p.delivery == SendDelivery.Steer && runs.isActive(session)) {
            hook.steer(prepared)
            return result(false).also { withContext(NonCancellable) { receipts.put(sent, it) } }
        }
        val stops = hook.stops(prepared)
        if (hook.lifts(p)) hook.laned(session) { inbox.resume(session) }
        hook.ready(prepared, p)
        suspend fun enqueue() = hook.laned(session) {
            hook.unblock(session)
            inbox.enqueue(prepared.agent, session, hook.queued(prepared), commit = { write -> admit(result(true), write) })
            harness.log.publish(prepared.agent, session, AgentEvent.QueueChanged(inbox.queued(session).map { it.display }))
            hook.pump(session)
        }
        val queue = p.delivery == SendDelivery.Queue ||
            p.delivery == SendDelivery.QueueIfBusy && (runs.isActive(session) || harness.interactions.open(session)) ||
            hook.steers && p.delivery == SendDelivery.Turn && harness.interactions.open(session)
        if (queue) { enqueue(); return result(true) }
        hook.unblock(session)
        return try { hook.start(prepared, stops, admit) }
        catch (e: Runs.Busy) {
            if (p.delivery != SendDelivery.QueueIfBusy) throw e
            enqueue()
            result(true)
        }
    }
}
