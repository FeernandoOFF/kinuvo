package kinuvo.protocol.session

import kinuvo.protocol.Api
import kinuvo.protocol.routine.Routine
import kinuvo.protocol.surface.SurfaceAction
import kinuvo.protocol.agent.AgentId
import kotlinx.serialization.Serializable

/** [voice] marks [text] as transcribed from voice chat; [requireNoInterrupts] checks open interrupts only for new submissions. */
@Serializable
data class SendParams(val agentId: AgentId, val sessionId: SessionId? = null, val text: String, val attachments: List<String> = emptyList(), val voice: Boolean = false, val submissionId: String? = null, val action: SurfaceAction? = null, val delivery: SendDelivery = SendDelivery.Turn, val discovery: Boolean = false, val requireNoInterrupts: Boolean = false)

/** [QueueIfBusy] starts a turn or queues it at admission, without steering. */
@Serializable
enum class SendDelivery { Turn, Queue, Steer, QueueIfBusy }

@Serializable
data class QueuedMessage(val id: String, val text: String, val attachments: List<Attachment> = emptyList())

@Serializable
data class CancelQueuedParams(val agentId: AgentId, val sessionId: SessionId, val id: String)

/** [activation] is set for a `/skill` command; [message] is what was sent to the model; [queued] records admission. */
@Serializable
data class SendResult(val sessionId: SessionId, val runId: RunId, val message: String, val activation: SessionEntry.Activation? = null, val queued: Boolean = false)

/** Replaces the Session's [SessionSettings]; they apply from its next run. A null connection keeps the Session's unless [clearConnection]. */
@Serializable
data class ConfigureSessionParams(val agentId: AgentId, val sessionId: SessionId, val settings: SessionSettings, val clearConnection: Boolean = false)

/** Sets one harness option of [connectionId] for the Session, applied live when its harness session is open. */
@Serializable
data class SetHarnessOptionParams(val agentId: AgentId, val sessionId: SessionId, val connectionId: String, val optionId: String, val value: String)

/** Renames the Session (blank: back to its first message) or marks it a favorite; null fields stay as they are. */
@Serializable
data class UpdateSessionParams(
    val agentId: AgentId,
    val sessionId: SessionId,
    val title: String? = null,
    val favorite: Boolean? = null,
    val settled: Boolean? = null,
    /** True marks the Session read. */
    val seen: Boolean? = null,
)

@Serializable
data class StopParams(val sessionId: SessionId)

/** [before] is the last Session ID of the previous page. Lists the user's Sessions, or with [routineId] that Routine's. */
@Serializable
data class SessionsParams(val agentId: AgentId, val before: SessionId? = null, val limit: Int = 30, val routineId: String? = null, val favoritesOnly: Boolean = false)

@Serializable
data class SessionListParams(val agentId: AgentId, val limit: Int = 30)

@Serializable
data class SessionParams(val agentId: AgentId, val sessionId: SessionId)

/**
 * Subscribes to a Session: the server sends a [SessionChange.Snapshot] as an [Api.Update], then frames until
 * [SessionOperations.Unsubscribe]. The snapshot holds the entries from [after] on, or only the last [limit] when there is no [after]
 * or more than [limit] entries are behind; older ones load with [SessionOperations.History]. [rewrite] is the
 * [SessionSnapshot.rewrite] the client holds: entries before [after] rewritten since then come back as a new snapshot.
 */
@Serializable
data class SubscribeParams(val agentId: AgentId, val sessionId: SessionId, val after: Int? = null, val limit: Int = 100, val rewrite: Long? = null)

@Serializable
data class UnsubscribeParams(val sessionId: SessionId)

/** Up to [limit] entries before seq [before]. */
@Serializable
data class HistoryParams(val agentId: AgentId, val sessionId: SessionId, val before: Int, val limit: Int = 100)

/** Forward entries in [after, cutoff), checked against the snapshot's [rewrite] on every page. */
@Serializable
data class HistoryRangeParams(val agentId: AgentId, val sessionId: SessionId, val after: Int, val cutoff: Int, val rewrite: Long?, val limit: Int = 100)

/** [next] is the next position to request; recovery finishes when it equals the fixed cutoff. */
@Serializable
data class HistoryRangePage(val entries: List<SessionChange.Entry>, val next: Int, val rewrite: Long?)
