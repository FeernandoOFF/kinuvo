@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.harness.remote

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.plugin.Remote
import kinuvo.server.plugin.RemoteFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.test.*

private class ViewSource : Remote, Remote.Connection {
    val session = SessionId("source")
    val updates = Channel<Remote.Update>(Channel.UNLIMITED)
    val history = mutableListOf<SessionChange.Entry>()
    val ranges = mutableListOf<HistoryRangeParams>()
    val sent = mutableListOf<SendParams>()
    val cancels = mutableListOf<SessionParams>()
    var result = RemoteReceipt("remote", false)
    var receiptAvailable = false
    var sendGate: CompletableDeferred<Unit>? = null
    var receiptGate: CompletableDeferred<Unit>? = null
    val receiptLookups = mutableListOf<String>()
    var confirmed = true
    var created = false
    var closed = false
    var rejection: RemoteFailure? = null
    override val status = Remote.Status.Online
    override suspend fun connect(linkId: String) = this
    override suspend fun agents() = emptyList<AgentInfo>()
    override suspend fun confirm(params: RemotePolicyParams) = RemotePolicyConfirmation(params.ceiling, confirmed)
    override suspend fun create(params: RemoteCreateParams): SessionId { created = true; return session }
    override suspend fun send(request: RemoteSendParams): SendResult {
        val params = request.input
        sent += params
        rejection?.let { throw it }
        sendGate?.await()
        receiptAvailable = true
        return SendResult(session, RunId(result.runId), params.text, queued = result.queued)
    }
    override suspend fun cancel(params: SessionParams) { cancels += params }
    override suspend fun answer(params: RemoteAnswerParams) = true
    override fun view(params: SubscribeParams) = updates.receiveAsFlow()
    override suspend fun receipt(params: RemoteReceiptParams): RemoteReceipt? { receiptLookups += params.submissionId; receiptGate?.await(); return result.takeIf { receiptAvailable } }
    override suspend fun history(params: HistoryRangeParams): HistoryRangePage {
        ranges += params
        val entries = history.filter { it.seq >= params.after && it.seq < params.cutoff }.take(params.limit)
        return HistoryRangePage(entries, entries.lastOrNull()?.seq?.plus(1) ?: params.after, params.rewrite)
    }
    override suspend fun close() { closed = true }
    fun snapshot(seq: Int = history.size, state: LiveState = LiveState()) {
        updates.trySend(Remote.Update.Snapshot(session, SessionSnapshot(seq, seq, emptyList(), state = state))).getOrThrow()
    }
    fun delta(change: SessionChange) {
        if (change is SessionChange.Entry) history += change
        updates.trySend(Remote.Update.Delta(session, RemoteSessionDelta(history.size, change))).getOrThrow()
    }
}

private class ViewStore : RunStore {
    var cursor: RemoteCursor? = null
    val entries = mutableListOf<SessionEntry>()
    var fail = false
    override suspend fun append(runId: RunId, entries: List<SessionEntry>) = error("Use the atomic port")
    override suspend fun remoteCursor() = cursor
    override suspend fun commitRemote(commits: List<RemoteCommit>, cursor: RemoteCursor) {
        check(!fail) { "checkpoint failed" }
        entries += commits.flatMap { it.entries }
        this.cursor = cursor
    }
}

private class ViewReceiver(val scope: CoroutineScope, val store: ViewStore = ViewStore()) {
    val events = mutableListOf<HarnessEvent>()
    val output = mutableListOf<AgentEvent>()
    val sink = object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) { output += event }
        override suspend fun commit(entries: List<SessionEntry>) = error("Use the atomic port")
    }
    lateinit var state: ExecutionState
    suspend fun open(source: ViewSource): ExecutionSession {
        val factory = RemoteExecutionFactory(source)
        val config = HarnessConnection("remote", "Remote", ExecutionConnection.Remote("link"))
        val registration = AgentRegistration(AgentId("alias"), "Alias", "remote", remoteAgentId = "agent")
        val binding = SessionBinding.of(SessionId("local"), sink, HarnessSink { events += it }, store, scope, policyCeiling = { PolicyCeiling(tolerance = "full") })
        state = binding.state
        return factory.open(config, registration, binding)
    }
    val input = ExecutionInput("hello", runId = RunId("local-run"), submissionId = "local-admission")
}

val RemoteViewTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("factory correlates events before receipt and catches up resets durably") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                receiving.state.begin()
                receiving.state.boundSink().publish(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running))
                val submission = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                source.delta(SessionChange.Run(AgUiEvent.RunStarted("source", "remote"), "remote", 0))
                source.delta(SessionChange.Run(AgUiEvent.TextMessageContent("answer", "hello"), "remote", 1))
                val question = PendingInteraction.Unsupported(InteractionId("q"), "answer")
                source.delta(SessionChange.Item(AgentEvent.InteractionRequested(question)))
                runCurrent()
                assertEquals(listOf<AgentEvent>(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running)), receiving.output)
                source.sendGate!!.complete(Unit); runCurrent(); submission.await()
                assertEquals("local-admission", source.sent.single().submissionId)
                assertEquals(listOf(question), receiving.state.snapshot().pending)
                repeat(450) { source.history += SessionChange.Entry(it, SessionEntry.AssistantMessage("$it", "m$it"), "remote") }
                source.history += SessionChange.Entry(450, SessionEntry.AssistantMessage("hello", "answer"), "remote")
                source.history += SessionChange.Entry(451, SessionEntry.RunEnded("remote", RunEndOutcome.Completed), "remote")
                source.snapshot(); runCurrent()
                repeat(2) { source.snapshot(); runCurrent() }
                assertEquals(452, receiving.store.cursor!!.position)
                assertEquals(451, receiving.store.entries.filterIsInstance<SessionEntry.AssistantMessage>().size)
                assertEquals(RunEndOutcome.Completed, receiving.store.entries.filterIsInstance<SessionEntry.RunEnded>().single().outcome)
                assertTrue(receiving.state.live().entries.isEmpty())
                assertTrue(receiving.state.snapshot().pending.isEmpty())
                assertTrue(source.ranges.size >= 3)
                assertEquals(1, receiving.events.count { it is HarnessEvent.TurnTerminal })
                assertTrue(receiving.events.filterIsInstance<HarnessEvent.Commit>().all { it.runId == RunId("local-run") })
                assertTrue(receiving.events.last() is HarnessEvent.TurnTerminal)
            } finally { session.close() }
            assertTrue(source.closed)
        }
    }
    test("an unconfirmed ceiling refuses production admission before Session creation") {
        with(testScope) {
            val source = ViewSource().apply { confirmed = false }
            val receiver = ViewReceiver(backgroundScope)
            assertFailsWith<IllegalArgumentException> { receiver.open(source) }
            assertFalse(source.created)
            assertTrue(source.sent.isEmpty())
            assertTrue(source.closed)
        }
    }

    test("idle and unrelated runs cannot complete queued input; its later cancellation does") {
        with(testScope) {
            val source = ViewSource().apply { result = RemoteReceipt("queued", true) }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                session.submit(receiving.input, SteeringSource.None)
                source.delta(SessionChange.Entry(0, SessionEntry.RunEnded("unrelated", RunEndOutcome.Completed), "unrelated"))
                source.delta(SessionChange.Item(AgentEvent.Idle)); source.snapshot(); runCurrent()
                assertTrue(receiving.events.none { it is HarnessEvent.TurnTerminal })
                source.result = source.result.copy(outcome = "Cancelled")
                source.receiptAvailable = true
                source.snapshot(); runCurrent()
                source.snapshot(); runCurrent()
                assertEquals(listOf(RunEndOutcome.Cancelled), receiving.events.filterIsInstance<HarnessEvent.TurnTerminal>().map { it.outcome })
            } finally { session.close() }
        }
    }
    test("failed transaction advances neither output nor cursor and loses once") {
        with(testScope) {
            val source = ViewSource()
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                session.submit(receiving.input, SteeringSource.None); runCurrent()
                val saved = receiving.store.cursor
                receiving.store.fail = true
                source.delta(SessionChange.Entry(0, SessionEntry.AssistantMessage("hello", "answer"), "remote"))
                runCurrent()
                assertEquals(saved, receiving.store.cursor)
                assertTrue(receiving.store.entries.isEmpty())
                assertEquals(1, receiving.events.count { it is HarnessEvent.Lost })
                assertTrue(receiving.events.none { it is HarnessEvent.TurnTerminal })
                assertTrue(source.closed)
                receiving.store.fail = false
                assertFailsWith<IllegalStateException> { session.submit(receiving.input, SteeringSource.None) }
            } finally { session.close() }
        }
    }
    test("scope cancellation closes the source without an explicit close") {
        with(testScope) {
            val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
            val source = ViewSource()
            val receiving = ViewReceiver(scope)
            val session = receiving.open(source)
            scope.cancel(); runCurrent()
            assertTrue(source.closed)
            session.close()
        }
    }
    test("a replacement driver resumes from its durable cursor and rejects replayed event indices") {
        with(testScope) {
            val source = ViewSource()
            val first = ViewReceiver(backgroundScope)
            val session = first.open(source)
            source.snapshot(); runCurrent()
            session.submit(first.input, SteeringSource.None)
            source.delta(SessionChange.Run(AgUiEvent.RunStarted("source", "remote"), "remote", 0))
            source.delta(SessionChange.Run(AgUiEvent.TextMessageContent("answer", "hello"), "remote", 1))
            source.delta(SessionChange.Entry(0, SessionEntry.AssistantMessage("hello", "answer"), "remote"))
            runCurrent(); session.close()
            val replacement = ViewSource().apply { history += source.history; receiptAvailable = true }
            val second = ViewReceiver(backgroundScope, first.store)
            val resumed = second.open(replacement)
            try {
                replacement.snapshot()
                replacement.delta(SessionChange.Run(AgUiEvent.TextMessageContent("answer", "hello"), "remote", 1))
                replacement.delta(SessionChange.Entry(1, SessionEntry.RunEnded("remote", RunEndOutcome.Completed), "remote"))
                runCurrent()
                assertEquals(1, second.store.entries.filterIsInstance<SessionEntry.AssistantMessage>().size)
                assertEquals(1, second.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
                assertTrue(second.events.none { it is HarnessEvent.Output })
                assertTrue(replacement.ranges.all { it.after >= 1 })
            } finally { resumed.close() }
        }
    }
    test("a lost binding can be replaced without clearing history fences or submission identity") {
        with(testScope) {
            val source = ViewSource()
            val first = ViewReceiver(backgroundScope)
            val session = first.open(source)
            source.snapshot(); runCurrent()
            session.submit(first.input, SteeringSource.None)
            source.delta(SessionChange.Entry(0, SessionEntry.AssistantMessage("hello", "answer"), "remote"))
            source.updates.close(); runCurrent()
            assertTrue(first.store.cursor!!.lost)
            assertEquals(1, first.events.count { it is HarnessEvent.Lost })
            session.close()
            val replacement = ViewSource().apply { history += source.history; receiptAvailable = true }
            val second = ViewReceiver(backgroundScope, first.store)
            val resumed = second.open(replacement)
            try {
                replacement.snapshot()
                replacement.delta(SessionChange.Entry(1, SessionEntry.RunEnded("remote", RunEndOutcome.Completed), "remote"))
                runCurrent()
                assertFalse(second.store.cursor!!.lost)
                assertEquals(2, second.store.cursor!!.position)
                assertEquals(1, second.store.entries.filterIsInstance<SessionEntry.AssistantMessage>().size)
                assertEquals(RunId("local-run"), second.events.filterIsInstance<HarnessEvent.TurnTerminal>().single().runId)
                assertTrue(replacement.ranges.all { it.after >= 1 })
                resumed.submit(second.input.copy(runId = RunId("next"), submissionId = "next"), SteeringSource.None)
                replacement.updates.trySend(Remote.Update.Snapshot(replacement.session, SessionSnapshot(0, 0, emptyList())))
                runCurrent()
                assertTrue(second.store.cursor!!.lost)
            } finally { resumed.close() }
        }
    }
    test("an accepted staged answer stays pending when a later snapshot unstages it") {
        with(testScope) {
            val source = ViewSource()
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                session.submit(receiving.input, SteeringSource.None)
                val question = PendingInteraction.Unsupported(InteractionId("q"), "answer")
                source.snapshot(state = LiveState(pending = listOf(question)))
                runCurrent()
                assertTrue(session.respond(question.id, InteractionAnswer.Questions()) == true)
                source.snapshot(state = LiveState(pending = listOf(question), staged = setOf(question.id)))
                runCurrent()
                assertEquals(setOf(question.id), receiving.store.cursor!!.interactions.staged)
                assertTrue(receiving.store.cursor!!.resolved.isEmpty())
                source.snapshot(state = LiveState(pending = listOf(question)))
                runCurrent()
                assertEquals(listOf(question), receiving.state.snapshot().pending)
                assertEquals(listOf(question), receiving.store.cursor!!.interactions.pending)
                assertTrue(receiving.store.cursor!!.interactions.staged.isEmpty())
                assertTrue(receiving.output.none { it is AgentEvent.InteractionResolved })
                source.delta(SessionChange.Item(AgentEvent.InteractionResolved(question.id)))
                runCurrent()
                assertTrue(receiving.state.snapshot().pending.isEmpty())
                assertEquals(setOf("q"), receiving.store.cursor!!.resolved)
            } finally { session.close() }
        }
    }
    test("a Stop that reaches the source before it has the prompt is sent again once the receipt arrives") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                val submission = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                session.cancel()
                assertEquals(1, source.cancels.size)
                source.sendGate!!.complete(Unit); runCurrent(); submission.await()
                assertEquals(2, source.cancels.size)
                assertEquals(0L, testScheduler.currentTime)
            } finally { session.close() }
        }
    }
    test("a Stop that reaches the source before it has a prompt whose send was cancelled is sent again once the source shows it") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                val submission = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                session.cancel()
                submission.cancel(); runCurrent()
                assertEquals(1, source.cancels.size)
                source.receiptAvailable = true
                source.delta(SessionChange.Entry(0, SessionEntry.UserMessage("hello", submissionId = "local-admission"), "remote"))
                runCurrent()
                assertEquals(2, source.cancels.size)
                assertEquals(0L, testScheduler.currentTime)
            } finally { session.close() }
        }
    }
    test("a Stop after the source accepted the prompt is sent once") {
        with(testScope) {
            val source = ViewSource()
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                session.submit(receiving.input, SteeringSource.None)
                session.cancel()
                source.delta(SessionChange.Entry(0, SessionEntry.UserMessage("hello", submissionId = "local-admission"), "remote"))
                source.snapshot(); runCurrent()
                assertEquals(1, source.cancels.size)
            } finally { session.close() }
        }
    }
    test("a send cancelled before the source has it ends its turn as cancelled at once, and is cancelled at the source if it lands late") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                val submission = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                submission.cancel(); runCurrent()
                assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("local-run"), RunEndOutcome.Cancelled)), receiving.events.filterIsInstance<HarnessEvent.TurnTerminal>())
                assertEquals(RunEndOutcome.Cancelled, receiving.store.entries.filterIsInstance<SessionEntry.RunEnded>().single().outcome)
                assertEquals(0L, testScheduler.currentTime)
                assertTrue(source.cancels.isEmpty())
                source.receiptAvailable = true
                source.snapshot(); runCurrent()
                assertEquals(1, source.cancels.size)
                source.snapshot(); runCurrent()
                assertEquals(1, source.cancels.size)
            } finally { session.close() }
        }
    }
    test("a Stop ends its send's turn even when the source can't say whether it has the prompt") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                val submission = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                source.receiptGate = CompletableDeferred()
                submission.cancel(); runCurrent()
                assertTrue(receiving.events.none { it is HarnessEvent.TurnTerminal })
                advanceTimeBy(5.seconds); runCurrent()
                assertEquals(listOf(HarnessEvent.TurnTerminal(RunId("local-run"), RunEndOutcome.Cancelled)), receiving.events.filterIsInstance<HarnessEvent.TurnTerminal>())
            } finally { session.close() }
        }
    }
    test("a Stop before the Session gets to the prompt still ends its turn") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                val first = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                first.cancel(); runCurrent()
                source.receiptGate = CompletableDeferred()
                source.snapshot(); runCurrent()
                val second = async { session.submit(receiving.input.copy(runId = RunId("second-run"), submissionId = "second"), SteeringSource.None) }
                runCurrent()
                second.cancel(); runCurrent()
                assertTrue(HarnessEvent.TurnTerminal(RunId("second-run"), RunEndOutcome.Cancelled) in receiving.events)
                source.receiptGate!!.complete(Unit); runCurrent()
            } finally { session.close() }
        }
    }
    test("a send that never lands stops being looked up") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                val submission = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                submission.cancel(); runCurrent()
                val id = requireNotNull(receiving.input.submissionId)
                repeat(30) { source.snapshot(); runCurrent() }
                assertEquals(21, source.receiptLookups.count { it == id })
            } finally { session.close() }
        }
    }
    test("a send cancelled after the source accepted it keeps its turn open for the source's end") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                val submission = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                source.receiptAvailable = true
                submission.cancel(); runCurrent()
                assertTrue(receiving.events.none { it is HarnessEvent.TurnTerminal })
                assertTrue(receiving.store.entries.none { it is SessionEntry.RunEnded })
            } finally { session.close() }
        }
    }
    test("a Stop's pending cancel does not outlive its submission, so a refused prompt leaves the next turn alone") {
        with(testScope) {
            val source = ViewSource().apply { sendGate = CompletableDeferred() }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                val first = async { session.submit(receiving.input, SteeringSource.None) }
                runCurrent()
                session.cancel()
                assertEquals(1, source.cancels.size)
                source.result = RemoteReceipt("remote", false, outcome = "Failed", reason = "refused")
                source.receiptAvailable = true
                source.snapshot(); runCurrent()
                assertEquals(1, receiving.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
                source.sendGate!!.complete(Unit); runCurrent(); first.await()
                source.result = RemoteReceipt("next-remote", false)
                session.submit(receiving.input.copy(runId = RunId("next"), submissionId = "next"), SteeringSource.None)
                source.delta(SessionChange.Entry(0, SessionEntry.UserMessage("hello", submissionId = "next"), "next-remote"))
                source.snapshot(); runCurrent()
                assertEquals(1, source.cancels.size)
            } finally { session.close() }
        }
    }
    test("a message the source never got does not block the next one, even after the binding is replaced") {
        with(testScope) {
            val source = ViewSource().apply { rejection = RemoteFailure(WireErrorCode.Unavailable, "Remote Server unavailable") }
            val first = ViewReceiver(backgroundScope)
            val session = first.open(source)
            source.snapshot(); runCurrent()
            assertFailsWith<RemoteFailure> { session.submit(first.input, SteeringSource.None) }
            session.close()
            val back = ViewSource()
            val second = ViewReceiver(backgroundScope, first.store)
            val resumed = second.open(back)
            try {
                back.snapshot(); runCurrent()
                resumed.submit(second.input.copy(runId = RunId("next"), submissionId = "next"), SteeringSource.None)
                assertEquals(listOf<String?>("next"), back.sent.map { it.submissionId })
                val ended = second.store.entries.filterIsInstance<SessionEntry.RunEnded>().single()
                assertEquals("local-run", ended.runId)
                assertTrue(ended.outcome is RunEndOutcome.Failed)
                assertTrue(second.events.none { it is HarnessEvent.TurnTerminal })
            } finally { resumed.close() }
        }
    }
    test("a message the source did get still holds the next one back") {
        with(testScope) {
            val source = ViewSource().apply { rejection = RemoteFailure(WireErrorCode.Unavailable, "Remote Server unavailable") }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                assertFailsWith<RemoteFailure> { session.submit(receiving.input, SteeringSource.None) }
                source.rejection = null
                source.receiptAvailable = true
                assertFailsWith<ExecutionRejected> { session.submit(receiving.input.copy(runId = RunId("next"), submissionId = "next"), SteeringSource.None) }
                assertEquals(1, source.sent.size)
            } finally { session.close() }
        }
    }
    test("a definite rejection ends once and permits another submission") {
        with(testScope) {
            val source = ViewSource().apply { rejection = RemoteFailure(WireErrorCode.Conflict, "refused") }
            val receiving = ViewReceiver(backgroundScope)
            val session = receiving.open(source)
            try {
                source.snapshot(); runCurrent()
                assertFailsWith<ExecutionRejected> { session.submit(receiving.input, SteeringSource.None) }
                session.submit(receiving.input, SteeringSource.None)
                runCurrent()
                assertEquals(1, source.sent.size)
                assertEquals(1, receiving.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
                source.rejection = null
                session.submit(receiving.input.copy(runId = RunId("next"), submissionId = "next"), SteeringSource.None)
                assertEquals(2, source.sent.size)
            } finally { session.close() }
        }
    }
}
