package kinuvo.harness.remote

import kinuvo.harness.*
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.execution.RemoteReceipt
import kinuvo.protocol.session.*

internal data class RemoteTransition(
    val cursor: RemoteCursor,
    val commits: List<RemoteCommit> = emptyList(),
    val events: List<HarnessEvent> = emptyList(),
)

/** No transport, clocks or effects. The driver installs [RemoteTransition.cursor] only after its transaction commits. */
internal class RemoteReducer(private val cursor: RemoteCursor) {
    fun admit(submission: String, localRun: RunId): RemoteTransition {
        check(!cursor.lost) { "The source connection is lost" }
        val prior = cursor.submissions[submission]
        require(prior == null || prior.localRunId == localRun) { "Submission changed its local run" }
        return RemoteTransition(cursor.copy(submissions = cursor.submissions + (submission to (prior ?: RemoteSubmission(localRun)))))
    }

    fun receipt(submission: String, receipt: RemoteReceipt): RemoteTransition {
        if (cursor.lost) return RemoteTransition(cursor)
        val prior = cursor.submissions[submission] ?: return RemoteTransition(cursor)
        if (prior.terminal) return RemoteTransition(cursor)
        val old = prior.receipt
        if (old != null && (old.runId != receipt.runId || old.queued != receipt.queued ||
            old.consumingRunId != null && receipt.consumingRunId != null && old.consumingRunId != receipt.consumingRunId)) return lost("Remote receipt changed")
        val next = cursor.copy(submissions = cursor.submissions + (submission to prior.copy(receipt = if (old?.outcome != null && receipt.outcome == null) old else receipt)))
        val result = flush(next)
        return if (old == null && !result.cursor.submissions.getValue(submission).terminal) result.copy(events = result.events +
            next.interactions.pending.map { HarnessEvent.Output(prior.localRunId, AgentEvent.InteractionRequested(it)) } +
            next.interactions.staged.map { HarnessEvent.Output(prior.localRunId, AgentEvent.InteractionStaged(it)) }) else result
    }

    fun rejected(submission: String, reason: String): RemoteTransition = ended(submission, RunEndOutcome.Failed(reason))

    /** The submission's send was cancelled before the source had it. */
    fun abandoned(submission: String): RemoteTransition = ended(submission, RunEndOutcome.Cancelled)

    /** The source never got the submission; its turn was already reported as failed, so only the log needs the end. */
    fun undelivered(submission: String): RemoteTransition = ended(submission, RunEndOutcome.Failed("The message did not reach the other Server")).copy(events = emptyList())

    private fun ended(submission: String, outcome: RunEndOutcome): RemoteTransition {
        val prior = cursor.submissions[submission] ?: return RemoteTransition(cursor)
        if (cursor.lost || prior.terminal) return RemoteTransition(cursor)
        return RemoteTransition(cursor.copy(submissions = cursor.submissions + (submission to prior.copy(terminal = true))),
            listOf(RemoteCommit(prior.localRunId, listOf(SessionEntry.RunEnded(prior.localRunId.value, outcome, nativeRef = cursor.sessionId.value)))),
            listOf(HarnessEvent.TurnTerminal(prior.localRunId, outcome)))
    }

    fun beginSnapshot(sessionId: SessionId, snapshot: SessionSnapshot): RemoteTransition {
        if (cursor.lost) return RemoteTransition(cursor)
        if (sessionId != cursor.sessionId) return RemoteTransition(cursor)
        if (snapshot.seq < cursor.position || cursor.initialized && snapshot.rewrite != cursor.rewrite)
            return lost("Remote committed history changed")
        return RemoteTransition(cursor.copy(initialized = true, rewrite = snapshot.rewrite))
    }

    /** Called only after fixed-cutoff history has durably reached [snapshot.seq]. */
    fun snapshot(sessionId: SessionId, snapshot: SessionSnapshot): RemoteTransition {
        if (sessionId != cursor.sessionId || cursor.lost) return RemoteTransition(cursor)
        if (snapshot.seq != cursor.position || snapshot.rewrite != cursor.rewrite) return lost("Remote snapshot gap")
        var result = RemoteTransition(cursor)
        for (event in snapshot.run) result = result.then { RemoteReducer(it).run(event) }
        if (snapshot.state.executionPhase == ExecutionPhase.Lost) return result.then { RemoteReducer(it).lost("Source execution lost") }
        for (pending in cursor.interactions.pending.filter { old -> snapshot.state.pending.none { it.id == old.id } })
            result = result.then { RemoteReducer(it).item(AgentEvent.InteractionResolved(pending.id)) }
        for (pending in snapshot.state.pending) result = result.then { RemoteReducer(it).item(AgentEvent.InteractionRequested(pending)) }
        for (id in cursor.interactions.staged - snapshot.state.staged) result = result.then { RemoteReducer(it).item(AgentEvent.InteractionUnstaged(id)) }
        for (id in snapshot.state.staged) result = result.then { RemoteReducer(it).item(AgentEvent.InteractionStaged(id)) }
        return result
    }

    fun change(sessionId: SessionId, change: SessionChange): RemoteTransition {
        if (sessionId != cursor.sessionId || cursor.lost) return RemoteTransition(cursor)
        return when (change) {
            is SessionChange.Entry -> entry(change)
            is SessionChange.Run -> run(change)
            is SessionChange.Item -> item(change.event)
            is SessionChange.Continued -> {
                var result = RemoteTransition(cursor)
                change.entries.forEachIndexed { index, value ->
                    result = result.then { RemoteReducer(it).entry(SessionChange.Entry(change.firstSeq + index, value, change.entryRunIds.getOrNull(index))) }
                }
                change.run.forEach { value -> result = result.then { RemoteReducer(it).run(value) } }
                result
            }
            is SessionChange.Snapshot -> lost("Unexpected Remote reset")
        }
    }

    private fun entry(change: SessionChange.Entry): RemoteTransition {
        if (cursor.lost || change.seq < cursor.position) return RemoteTransition(cursor)
        if (change.seq != cursor.position) return lost("Remote committed history gap")
        var next = cursor.copy(position = change.seq + 1)
        if (cursor.submissions.values.none { !it.terminal }) return RemoteTransition(next)
        val runId = change.runId ?: return RemoteTransition(next)
        val run = next.runs[runId] ?: RemoteRun()
        val value = change.entry
        if (value is SessionEntry.RunStarted && value.runId != runId || value is SessionEntry.RunEnded && value.runId != runId)
            return lost("Remote run attribution changed")
        val submission = (value as? SessionEntry.UserMessage)?.submissionId ?: run.submissionId
        val entries = if (value is SessionEntry.RunStarted || value is SessionEntry.RunEnded || value is SessionEntry.UserMessage) run.entries else run.entries + value
        val mapped = mapEntry(value, cursor.sessionId.value)
        val confirmed = listOfNotNull(mapped.identity()) + if (mapped is SessionEntry.Notice) mapped.draft.mapNotNull { it.identity() } else emptyList()
        next = next.copy(runs = next.runs.mapValues { (_, other) -> other.copy(live = other.live.on(mapped)) } +
            (runId to run.copy(submissionId = submission, entries = entries, confirmed = run.confirmed + confirmed,
                terminal = (value as? SessionEntry.RunEnded) ?: run.terminal, live = run.live.on(mapped))))
        return flush(next)
    }

    private fun run(change: SessionChange.Run): RemoteTransition {
        if (cursor.lost || cursor.submissions.values.none { !it.terminal }) return RemoteTransition(cursor)
        val expected = cursor.submissions.values.filter { !it.terminal }.mapNotNull { it.receipt?.let { receipt -> receipt.consumingRunId ?: receipt.runId.takeUnless { receipt.queued } } }
        if (expected.size == cursor.submissions.values.count { !it.terminal } && expected.none { change.runId == it || change.runId.startsWith("$it~") }) return RemoteTransition(cursor)
        val run = cursor.runs[change.runId] ?: RemoteRun()
        if (change.index <= run.index) return RemoteTransition(cursor)
        if (change.index != run.index + 1) {
            // A run first seen mid-way that no receipt awaits yet is ignored: an abandoned send that landed late, or ours before its receipt, whose next event then loses.
            val awaited = expected.any { change.runId == it || change.runId.startsWith("$it~") }
            return if (run.index == -1 && !awaited) RemoteTransition(cursor) else lost("Remote run event gap")
        }
        val event = change.event
        if (event is AgUiEvent.RunStarted && (event.threadId != cursor.sessionId.value || event.runId != change.runId) ||
            event is AgUiEvent.RunFinished && (event.threadId != cursor.sessionId.value || event.runId != change.runId))
            return RemoteTransition(cursor)
        if (run.index == -1 && event !is AgUiEvent.RunStarted) return lost("Remote run start missing")
        if (event is AgUiEvent.RunError && event.code == "kinuvo:lost") return lost("Source execution lost")
        var tools = run.tools
        fun id(value: String) = "remote:${cursor.sessionId.value}:$value"
        val mapped = when (event) {
            is AgUiEvent.TextMessageContent -> AgentEvent.TextMessageContent(id(event.messageId), event.delta)
            is AgUiEvent.ReasoningMessageContent -> AgentEvent.ThinkingContent(id(event.messageId), event.delta)
            is AgUiEvent.ToolCallStart -> { tools = tools + (event.toolCallId to RemoteTool(event.toolCallName)); null }
            is AgUiEvent.ToolCallArgs -> { tools[event.toolCallId]?.let { tools = tools + (event.toolCallId to it.copy(args = it.args + event.delta)) }; null }
            is AgUiEvent.ToolCallEnd -> tools[event.toolCallId]?.let { AgentEvent.ToolCallStart(ToolCallId(id(event.toolCallId)), it.name, it.args) }
            is AgUiEvent.ToolCallResult -> AgentEvent.ToolCallResult(ToolCallId(id(event.toolCallId)), event.content, false)
            // A wire finish can park an interrupted run. Only the durable RunEnded closes the local run.
            else -> null
        }?.takeUnless { output ->
            output.identity()?.let { identity -> cursor.runs.values.any { identity in it.confirmed } } == true
        }
        return flush(cursor.copy(runs = cursor.runs + (change.runId to run.copy(index = change.index, tools = tools, output = run.output + listOfNotNull(mapped), live = mapped?.let { run.live.on(it) } ?: run.live))))
    }

    private fun item(event: AgentEvent): RemoteTransition {
        if (event is AgentEvent.ExecutionPhaseChanged && event.phase == ExecutionPhase.Lost) return lost("Source execution lost")
        if (event is AgentEvent.Idle || event is AgentEvent.ExecutionPhaseChanged) return RemoteTransition(cursor)
        if (event is AgentEvent.InteractionRequested && event.interaction.id.value in cursor.resolved) return RemoteTransition(cursor)
        if (event is AgentEvent.InteractionResolved && event.id.value in cursor.resolved) return RemoteTransition(cursor)
        if (event !is AgentEvent.InteractionRequested && event !is AgentEvent.InteractionResolved && event !is AgentEvent.InteractionStaged && event !is AgentEvent.InteractionUnstaged)
            return RemoteTransition(cursor)
        val next = cursor.copy(interactions = cursor.interactions.on(event),
            resolved = if (event is AgentEvent.InteractionResolved) cursor.resolved + event.id.value else cursor.resolved)
        val active = cursor.submissions.values.singleOrNull { !it.terminal && it.receipt != null }
        return RemoteTransition(next, events = active?.let { listOf(HarnessEvent.Output(it.localRunId, event)) }.orEmpty())
    }

    fun lost(reason: String): RemoteTransition = if (cursor.lost) RemoteTransition(cursor)
        else RemoteTransition(cursor.copy(lost = true), events = listOf(HarnessEvent.Lost(reason)))

    private fun flush(start: RemoteCursor): RemoteTransition {
        var next = start
        val commits = mutableListOf<RemoteCommit>()
        val events = mutableListOf<HarnessEvent>()
        for ((submission, state) in start.submissions) {
            if (state.terminal) continue
            val receipt = state.receipt ?: continue
            val remoteRun = next.runIdFor(submission)
            val runs = next.runsFor(submission)
            val run = remoteRun?.let { next.runs[it] }
            val entries = runs.values.flatMap { it.entries }.map { mapEntry(it, start.sessionId.value) }
            if (entries.isNotEmpty()) commits += RemoteCommit(state.localRunId, entries)
            var outcome = when (receipt.outcome) {
                "Cancelled" -> RunEndOutcome.Cancelled
                "Failed" -> RunEndOutcome.Failed(receipt.reason ?: "Remote submission failed")
                else -> run?.terminal?.outcome
            }
            val draft = if (outcome != null) next.draftFor(submission) else emptyList()
            val confirmed = next.runs.values.flatMap { it.confirmed }.toSet() + draft.mapNotNull { it.identity() }
            runs.values.flatMap { it.output }.filterNot { it.identity() in confirmed }.forEach { events += HarnessEvent.Output(state.localRunId, it) }
            if (outcome != null) {
                if (draft.isNotEmpty()) {
                    commits += RemoteCommit(state.localRunId, listOf(SessionEntry.Notice("remote-unconfirmed:${state.localRunId.value}", "remote_output_unconfirmed", "The source ended without confirming this output.", draft)))
                    if (outcome == RunEndOutcome.Completed) outcome = RunEndOutcome.Failed("Source output was not confirmed")
                }
                commits += RemoteCommit(state.localRunId, listOf(SessionEntry.RunEnded(state.localRunId.value, outcome, nativeRef = start.sessionId.value)))
                next.interactions.pending.forEach { events += HarnessEvent.Output(state.localRunId, AgentEvent.InteractionResolved(it.id)) }
                events += HarnessEvent.TurnTerminal(state.localRunId, outcome)
                next = next.copy(submissions = next.submissions + (submission to state.copy(terminal = true)),
                    resolved = next.resolved + next.interactions.pending.map { it.id.value }, interactions = LiveState())
            }
            next = next.copy(runs = next.runs + runs.mapValues { (_, value) -> value.copy(entries = emptyList(), output = emptyList()) })
        }
        return RemoteTransition(next, commits, events)
    }
}

private fun RemoteTransition.then(reduce: (RemoteCursor) -> RemoteTransition): RemoteTransition = reduce(cursor).let {
    RemoteTransition(it.cursor, commits + it.commits, events + it.events)
}

private fun mapEntry(entry: SessionEntry, session: String): SessionEntry {
    fun id(value: String) = "remote:$session:$value"
    return when (entry) {
        is SessionEntry.AssistantMessage -> entry.copy(messageId = entry.messageId?.let(::id))
        is SessionEntry.Reasoning -> entry.copy(id = entry.id?.let(::id), messageId = entry.messageId?.let(::id))
        is SessionEntry.Notice -> entry.copy(id = id(entry.id), draft = entry.draft.map { mapEntry(it, session) })
        is SessionEntry.ToolCall -> entry.copy(id = ToolCallId(id(entry.id.value)))
        is SessionEntry.ToolResult -> entry.copy(id = ToolCallId(id(entry.id.value)), attachments = emptyList())
        else -> entry
    }
}

private fun AgentEvent.identity(): SessionEntryIdentity? = when (this) {
    is AgentEvent.TextMessageContent -> SessionEntry.AssistantMessage("", messageId).identity()
    is AgentEvent.ThinkingContent -> SessionEntry.Reasoning("", messageId = messageId).identity()
    is AgentEvent.ToolCallStart -> SessionEntry.ToolCall(toolCallId, toolCallName, args).identity()
    is AgentEvent.ToolCallResult -> SessionEntry.ToolResult(toolCallId, "", content, isError).identity()
    else -> null
}
