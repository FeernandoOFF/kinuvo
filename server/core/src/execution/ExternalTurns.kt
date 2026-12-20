package kinuvo.server.execution

import kinuvo.harness.ExecutionInput
import kinuvo.harness.liveVoiceInstructions
import kinuvo.harness.ExecutionRejected
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.session.*
import kinuvo.server.Runs
import kinuvo.server.SessionLog
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.uuid.Uuid

/** Sends turns to external Sessions: each is a run of its Session's runner, over the durable binding that [bindings] keeps. */
class ExternalTurns(
    private val bindings: ExecutionBindings,
    private val runs: Runs,
    private val log: SessionLog,
    private val resolve: (String) -> AttachmentData = { error("Attachments unavailable") },
    private val create: suspend (AgentId) -> SessionInfo = { bindings.create(it, null) },
) {
    /**
     * Starts [p] as a run of its external Session, or of a new one. [report] is a Sub-agent's report the run carries instead of a user message.
     * [onRejected] and [onStopped] restore a report the harness refused or a Stop kept from reaching it. [commit] wraps the journal write that
     * makes the send durable, e.g. with its receipt.
     */
    suspend fun send(
        p: SendParams,
        report: SessionEntry.ToolReport?,
        kind: Runs.Kind = if (report != null) Runs.Kind.Wake else Runs.Kind.User,
        onRejected: suspend (ExecutionRejected) -> Unit = {},
        onStopped: suspend () -> Unit = {},
        commit: suspend (SendResult, suspend () -> Unit) -> Unit = { _, write -> write() },
        stops: Long? = null,
    ): SendResult {
        require(p.delivery == SendDelivery.Turn) { "This external harness does not support Queue or Steer" }
        require(p.text.isNotBlank() || p.attachments.isNotEmpty())
        require(p.attachments.size <= MAX_ATTACHMENTS && p.attachments.distinct().size == p.attachments.size)
        val attachments = p.attachments.map(resolve)
        require(attachments.sumOf { it.attachment.size } <= MAX_ATTACHMENT_TOTAL_BYTES)
        val submission = p.submissionId ?: Uuid.random().toString()
        val retry = bindings.sessionOfSubmission(p.agentId, submission)
        val id = p.sessionId ?: retry ?: create(p.agentId).id
        bindings.session(p.agentId, id)
        val saved = bindings.record(id)
        if (submission in saved.submissions) {
            val prior = log.entries(p.agentId, id).filterIsInstance<SessionEntry.UserMessage>().firstOrNull { it.submissionId == submission }
            require(prior == null || prior.copy(writtenAt = null) == SessionEntry.UserMessage(p.text, attachments = attachments.map { it.attachment }, voice = p.voice, submissionId = submission, action = p.action)) { "Submission identity reused with different content" }
            return SendResult(id, RunId(submission), p.text)
        }
        val result = SendResult(id, RunId(submission), p.text)
        bindings.admission(id).withLock {
            val r = bindings.record(id)
            check(r.connection == bindings.registry.configured(r.agentId) && r.registration == bindings.registry.registration(r.agentId)) { "Execution configuration changed" }
            bindings.admit(r)
            check(!r.archived && !r.closed && !r.lost && r.failure == null)
            check(runs.isActive(id) || runs.runnerOrNull(id)?.state()?.phase.let { it == null || it == ExecutionPhase.Idle }) { "Execution is not idle" }
            attachments.forEach { require(it.attachment.mimeType in r.support.supportedMimeTypes) { "Unsupported attachment type" } }
            val agent = r.registration.serverToolAgent()
            val input = report ?: SessionEntry.UserMessage(p.text, attachments = attachments.map { it.attachment }, voice = p.voice, submissionId = submission, action = p.action)
            val handoff = if (r.handoff != null) buildContextHandoff(log.entries(p.agentId, id).withIndex().toList(), handoffBudget(currentInput = tokens(p.text)), freshSession = true) else null
            val options = bindings.clampModes(agent, log.storedSettings(p.agentId, id)).harnessOptions[r.connection.id].orEmpty()
            val text = listOfNotNull(handoff?.text?.ifEmpty { null }, liveVoiceInstructions.takeIf { p.voice }, p.text).joinToString("\n\n")
            // Each attempt is its own run, so a submission delivered again after a crash is sealed again if it is cut short.
            val started = SessionEntry.RunStarted(submission, kind.name.lowercase(), r.connection.id, nativeRef = r.externalSessionId)
            val handoffEntry = handoff?.takeIf { it.text.isNotEmpty() }?.let { h -> SessionEntry.ContextHandoff("handoff:$submission", r.connection.id, r.connection.name,
                resumed = false, itemCount = h.selected.size, fromSeq = h.selected.minOrNull(), toSeq = h.selected.maxOrNull(), omittedCount = h.omitted.size, fallbackReason = r.handoff) }
            val external = ExternalRun(r.generation, listOf(input), { r.externalSessionId },
                admit = { append ->
                    bindings.admitting(id, submission, listOf(started, input), commit = { save -> append { write -> commit(result, save); write() } })
                    bindings.admitted(id)
                    handoffEntry?.let { log.appendAll(p.agentId, id, listOf(it)) }
                },
                awaitsSource = { run -> run.value in bindings.pendingRemoteRuns(id) },
                accepted = { accepted -> bindings.accepted(id, r.generation, submission, accepted.messageId, handoff != null) },
                rejected = report?.let {
                    { e ->
                        withContext(NonCancellable) {
                            bindings.unmarkHandoffSent(id, r.generation)
                            bindings.forget(id, submission)
                            onRejected(e)
                        }
                    }
                },
                unsent = { if (report != null) withContext(NonCancellable) { bindings.unmarkHandoffSent(id, r.generation); bindings.forget(id, submission); onStopped() } },
            )
            runs.admit(id, Admission(agent, ExecutionInput(text, attachments, p.action, runId = RunId(submission), submissionId = submission, options = options), Runs.WhenBusy.Fail, kind,
                reserved = { if (handoff != null) bindings.markHandoffSent(id, r.generation) },
                external = external, stops = stops))
        }
        return result
    }

    /** Stops [sessionId]'s run: its harness is told to cancel and its run ends cancelled. */
    fun stop(sessionId: SessionId) = runs.stop(sessionId)
}
