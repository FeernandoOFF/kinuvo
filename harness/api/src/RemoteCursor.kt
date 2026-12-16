package kinuvo.harness

import kinuvo.protocol.execution.RemoteReceipt
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.session.*
import kotlinx.serialization.Serializable

/** Durable reducer state, committed with the mapped Session entries by the host. */
@Serializable
data class RemoteCursor(
    val sessionId: SessionId,
    val position: Int = 0,
    val rewrite: Long? = null,
    val initialized: Boolean = false,
    val submissions: Map<String, RemoteSubmission> = emptyMap(),
    val runs: Map<String, RemoteRun> = emptyMap(),
    val resolved: Set<String> = emptySet(),
    val interactions: LiveState = LiveState(),
    val lost: Boolean = false,
) {
    fun runIdFor(submission: String): String? = submissions[submission]?.receipt?.let { receipt ->
        receipt.consumingRunId ?: receipt.runId.takeUnless { receipt.queued }
            ?: runs.entries.firstOrNull { it.value.submissionId == submission }?.key
    }

    fun runsFor(submission: String): Map<String, RemoteRun> = runIdFor(submission).let { run ->
        runs.filterKeys { run != null && (it == run || it.startsWith("$run~")) }
    }

    fun draftFor(submission: String): List<SessionEntry> {
        val entries = linkedMapOf<SessionEntryIdentity?, SessionEntry>()
        for (entry in runsFor(submission).values.flatMap { it.live.entries }) {
            val key = entry.identity()
            val previous = entries[key]
            entries[key] = when {
                previous is SessionEntry.AssistantMessage && entry is SessionEntry.AssistantMessage -> previous.copy(text = previous.text + entry.text)
                previous is SessionEntry.Reasoning && entry is SessionEntry.Reasoning -> previous.copy(text = previous.text + entry.text)
                else -> entry
            }
        }
        return entries.values.toList()
    }

    /** The released, unconfirmed output, saved by the host in the same transaction as this cursor. */
    val draft: List<SessionEntry>
        get() = submissions.filterValues { !it.terminal }.keys.flatMap(::draftFor)
}

@Serializable
data class RemoteSubmission(val localRunId: RunId, val receipt: RemoteReceipt? = null, val terminal: Boolean = false)

@Serializable
data class RemoteRun(
    val index: Int = -1,
    val submissionId: String? = null,
    val entries: List<SessionEntry> = emptyList(),
    val output: List<AgentEvent> = emptyList(),
    val terminal: SessionEntry.RunEnded? = null,
    val tools: Map<String, RemoteTool> = emptyMap(),
    val confirmed: Set<SessionEntryIdentity> = emptySet(),
    val live: LiveState = LiveState(executionPhase = ExecutionPhase.Running),
)

@Serializable
data class RemoteTool(val name: String, val args: String = "")

data class RemoteCommit(val runId: RunId, val entries: List<SessionEntry>)
