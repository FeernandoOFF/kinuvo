package kinuvo.server.execution

import kinuvo.harness.ExecutionInput
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.server.Runs
import kotlinx.coroutines.Deferred

/** What a submission does when its Session is busy (ADR 0049). */
enum class Busy {
    /** Refused, e.g. a Workflow step or a Scheduler run that records Skipped. */
    Fail,
    /** Journalled in the run inbox and delivered in turn. */
    Queue,
    /** Held in memory until the Session is idle, e.g. a background ToolReport. */
    WaitThenStart,
}

/** A run asked of a Session's runner: [onEvent] sees its events, [reserved] runs once the Session is reserved for it. */
class Submission(
    val input: ExecutionInput,
    val kind: Runs.Kind,
    val busy: Busy,
    val onEvent: (suspend (AgentEvent) -> Unit)? = null,
    val reserved: (suspend () -> Unit)? = null,
)

/** [outcome] completes after the run's observers ran; null when nothing started. */
class SubmitResult(val runId: RunId?, val queued: Boolean, val outcome: Deferred<RunEndOutcome>?)
