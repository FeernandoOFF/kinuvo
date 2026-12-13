package kinuvo.server

import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.approval.TrustRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.uuid.Uuid
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId

/** Which risk levels run without an Approval: strict asks for everything, full skips risk-based Approvals. Deny rules apply to all. */
enum class Tolerance(val id: String, val autoUpTo: Risk?) {
    Strict("strict", null),
    Default("default", Risk.Low),
    Relaxed("relaxed", Risk.Medium),
    Full("full", Risk.High);

    companion object {
        val ids = entries.map { it.id }

        fun of(id: String) = requireNotNull(entries.firstOrNull { it.id == id }) { "Unknown Risk tolerance: $id" }
    }
}

/** Each Agent's Trust rules: what "Always allow" saved; plus the Server's, which every Agent follows. */
interface TrustRulesRepository {
    suspend fun get(agentId: AgentId): TrustRules
    /** Read-modify-write in one step. */
    suspend fun update(agentId: AgentId, transform: (TrustRules) -> TrustRules)
    suspend fun server(): TrustRules = TrustRules()
    suspend fun updateServer(transform: (TrustRules) -> TrustRules): Unit = error("Server rules can't be changed here")
}

/** [agentId]'s rules with the Server's added; Deny rules are checked first, so a Server block wins over any Trust rule. */
suspend fun TrustRulesRepository.effective(agentId: AgentId): TrustRules {
    val (a, s) = get(agentId) to server()
    fun join(x: List<String>, y: List<String>) = (x + y).distinct()
    return TrustRules(join(a.trusted, s.trusted), join(a.shell, s.shell), DenyRules(join(a.deny.tools, s.deny.tools), join(a.deny.shell, s.deny.shell)))
}

/** Trust rules from "Allow for this Session", per Session; kept in memory, so they end when the Server restarts. */
@OptIn(ExperimentalAtomicApi::class)
class SessionTrust {
    private val rules = AtomicReference(emptyMap<SessionId, TrustRules>())

    fun scope(sessionId: SessionId) = Scope(sessionId)

    inner class Scope internal constructor(private val sessionId: SessionId) {
        fun get() = rules.load()[sessionId] ?: TrustRules()
        fun update(transform: (TrustRules) -> TrustRules) = rules.update { it + (sessionId to transform(it[sessionId] ?: TrustRules())) }
    }
}

/** Hands pending Approvals (or `ask_user` forms) to the UI and resumes the waiting run when the user answers. */
@OptIn(ExperimentalAtomicApi::class)
class Broker<T>(private val settling: suspend (InteractionId, () -> Boolean) -> Boolean = { _, action -> action() }) {
    private val pending = AtomicReference(emptyMap<InteractionId, CompletableDeferred<T>>())

    fun register(): Pending {
        val id = InteractionId(Uuid.random().toString())
        val deferred = CompletableDeferred<T>()
        pending.update { it + (id to deferred) }
        return Pending(id, deferred)
    }

    inner class Pending internal constructor(val id: InteractionId, private val deferred: CompletableDeferred<T>) {
        suspend fun await(): T = deferred.await()

        /** The answer, or null once [timeout] passes unanswered; an answer already staged for this run keeps it waiting. */
        suspend fun await(timeout: Duration): T? {
            var answered = false
            val answer = withTimeoutOrNull(timeout) { deferred.await().also { answered = true } }
            if (answered) return answer
            return if (settling(id) { deferred.completeExceptionally(CancellationException("Timed out")) }) null else deferred.await()
        }
        fun close() = pending.update { it - id }
    }

    /** Whether a run still waits on [id]. */
    fun waiting(id: InteractionId): Boolean = pending.load()[id]?.isActive == true

    /** Returns false when nothing is waiting under [id] or it was already answered. */
    fun respond(id: InteractionId, answer: T): Boolean = pending.load()[id]?.complete(answer) == true
}

typealias ApprovalBroker = Broker<ApprovalDecision>

/**
 * [unattended] answers every call that needs an Approval instead of asking, e.g. denying in a Routine run. With [wait]
 * set, a call nobody answers in time is skipped and reported to [skipped] by tool name.
 */
class Approvals(
    val policy: Policy?,
    val broker: ApprovalBroker,
    val unattended: ApprovalDecision? = null,
    val wait: Duration? = null,
    val skipped: (String) -> Unit = {},
) {
    companion object {
        /** Everything runs without asking. */
        fun none() = Approvals(null, ApprovalBroker())
    }
}
