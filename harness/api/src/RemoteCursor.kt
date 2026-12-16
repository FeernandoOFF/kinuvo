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
)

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
