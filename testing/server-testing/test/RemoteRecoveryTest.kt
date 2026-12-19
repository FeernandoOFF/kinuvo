@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.testing.server

import arrow.core.raise.context.either
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.remote.RemoteExecutionFactory
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.SessionLog
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.server.store.AgentFiles
import kinuvo.server.store.FileStore
import kinuvo.server.store.RoomSessions
import kinuvo.server.execution.*
import kinuvo.server.plugin.Remote
import kinuvo.testing.fixedSources
import kinuvo.testing.testClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.io.files.Path
import java.nio.file.Files
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.*

private class RecoveringSource : Remote, Remote.Connection {
    val session = SessionId("source")
    var updates = Channel<Remote.Update>(Channel.UNLIMITED)
    val history = mutableListOf<SessionChange.Entry>()
    var sendGate: CompletableDeferred<Unit>? = null
    var receiptAvailable = false
    override val status = Remote.Status.Online
    override suspend fun connect(linkId: String) = this
    override suspend fun agents() = emptyList<AgentInfo>()
    override suspend fun confirm(params: RemotePolicyParams) = RemotePolicyConfirmation(params.ceiling, true)
    override suspend fun create(params: RemoteCreateParams) = session
    override suspend fun send(request: RemoteSendParams): SendResult {
        val params = request.input
        sendGate?.await()
        receiptAvailable = true
        return SendResult(session, RunId("remote"), params.text)
    }
    override suspend fun cancel(params: SessionParams) {}
    override suspend fun answer(params: RemoteAnswerParams) = true
    override fun view(params: SubscribeParams) = updates.receiveAsFlow()
    override suspend fun receipt(params: RemoteReceiptParams) = RemoteReceipt("remote", false).takeIf { receiptAvailable }
    override suspend fun history(params: HistoryRangeParams): HistoryRangePage {
        val entries = history.filter { it.seq >= params.after && it.seq < params.cutoff }.take(params.limit)
        return HistoryRangePage(entries, entries.lastOrNull()?.seq?.plus(1) ?: params.after, params.rewrite)
    }
    override suspend fun close() {}
    fun snapshot(run: List<SessionChange.Run> = emptyList()) { updates.trySend(Remote.Update.Snapshot(session, SessionSnapshot(history.size, history.size, emptyList(), run = run))).getOrThrow() }
    fun delta(change: SessionChange) {
        if (change is SessionChange.Entry) history += change
        updates.trySend(Remote.Update.Delta(session, RemoteSessionDelta(history.size, change))).getOrThrow()
    }
}

val RemoteRecoveryTest by testSuite(testConfig = TestConfig.testScope(true)) {
    for (mode in listOf("crash", "loss", "loss-resume", "receipt", "receipt-unconfirmed", "close", "resume-close", "receipt-close", "continuation-close", "crash-close", "rollback-close")) {
        val beforeReceipt = mode.startsWith("receipt")
        val unconfirmed = mode == "receipt-unconfirmed"
        val closing = mode.endsWith("close")
        test(when (mode) {
            "receipt" -> "output committed before receipt leaves no interrupted draft after restart"
            "receipt-unconfirmed" -> "output ended before receipt without confirmation leaves one unconfirmed Notice after restart"
            "loss-resume" -> "a resume in the same process after a Remote run was lost applies the source's terminal once"
            "close" -> "explicitly closing a pending Remote run seals its output and terminal"
            "resume-close" -> "loss then resume and fresh text survive immediate close and restart once"
            "receipt-close" -> "receipt release then immediate close preserves streamed text after restart once"
            "continuation-close" -> "a message continued across interrupted runs survives close and restart once"
            "crash-close" -> "a crash after the close Notice commits leaves one outcome and forbids source confirmation on resume"
            "rollback-close" -> "a crash inside the close transaction rolls back the Notice and retries close once"
            else -> "$mode during a Remote run resumes to the source terminal without a local interrupted terminal"
        }) {
            with(testScope) {
                val directory = Files.createTempDirectory("kinuvo-remote-recovery").toFile()
                val database = KinuvoDatabase.inMemory(requireNotNull(currentCoroutineContext()[ContinuationInterceptor]))
                val scope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
                try {
                    val files = AgentFiles(Path(directory.path))
                    val store = FileStore(files, RoomSessions(database, fixedSources()))
                    val agent = store.agents().single().id
                    val log = SessionLog(store, clock = testClock)
                    val streamed = StringBuilder()
                    log.onEvent { _, _, event -> if (event is AgentEvent.TextMessageContent) streamed.append(event.delta) }
                    val durable = RoomExecutionRecoveryStore(database)
                    var saves = 0
                    var crashClose = mode in setOf("crash-close", "rollback-close")
                    val recovery = object : ExecutionRecoveryStore by durable {
                        override suspend fun save(record: ExecutionRecovery) { saves++; durable.save(record) }
                        override suspend fun commitRemote(record: ExecutionRecovery, write: suspend () -> Unit) {
                            durable.commitRemote(record) {
                                write()
                                if (crashClose && record.closed && mode == "rollback-close") {
                                    crashClose = false
                                    error("crash after Notice write before close commits")
                                }
                            }
                            if (crashClose && record.closed) {
                                crashClose = false
                                error("crash after Notice and close commit")
                            }
                        }
                    }
                    val registry = ExecutionRegistry().apply {
                        save(HarnessConnection("remote", "Remote", ExecutionConnection.Remote("link")))
                        register(AgentRegistration(agent, "Agent", "remote", remoteAgentId = "source-agent"))
                    }
                    val source = RecoveringSource().apply { if (beforeReceipt) sendGate = CompletableDeferred() }
                    val first = ExternalFixture(registry, RemoteExecutionFactory(source).withToolFreeFixture(), scope, log, recovery)
                    val sent = first.send(SendParams(agent, null, "hello", submissionId = "admission"))
                    source.snapshot(); runCurrent()
                    val beforeOutput = saves
                    val run = listOf(
                        SessionChange.Run(AgUiEvent.RunStarted("source", "remote"), "remote", 0),
                        SessionChange.Run(AgUiEvent.TextMessageContent("answer", "hello"), "remote", 1),
                    )
                    run.forEach(source::delta)
                    if (!closing && !unconfirmed) source.delta(SessionChange.Entry(0, SessionEntry.AssistantMessage("hello", "answer"), "remote"))
                    runCurrent()
                    if (mode == "continuation-close") {
                        assertEquals(beforeOutput, saves)
                        source.delta(SessionChange.Run(AgUiEvent.RunFinished("source", "remote"), "remote", 2))
                        source.delta(SessionChange.Run(AgUiEvent.RunStarted("source", "remote~1"), "remote~1", 0))
                        source.delta(SessionChange.Run(AgUiEvent.TextMessageContent("answer", " world"), "remote~1", 1))
                        runCurrent()
                        assertEquals(beforeOutput, saves)
                    }
                    if (mode == "resume-close") {
                        advanceTimeBy(250); runCurrent()
                        assertEquals("hello", (recovery.load().single().draft.single() as SessionEntry.AssistantMessage).text)
                        source.updates.close(); runCurrent()
                        source.updates = Channel(Channel.UNLIMITED)
                        assertNull(either { first.resume(sent.sessionId) }.leftOrNull())
                        source.snapshot(run); runCurrent()
                        assertEquals("hello", (recovery.load().single().draft.single() as SessionEntry.AssistantMessage).text)
                        source.delta(SessionChange.Run(AgUiEvent.TextMessageContent("answer", " world"), "remote", 2))
                        runCurrent()
                    }
                    if (mode == "receipt-close") {
                        assertTrue(recovery.load().single().draft.isEmpty())
                        source.sendGate!!.complete(Unit); runCurrent()
                    }
                    if (closing) {
                        val text = if (mode in setOf("resume-close", "continuation-close")) "hello world" else "hello"
                        assertEquals(text, streamed.toString())
                        assertEquals(text, (recovery.load().single().draft.single() as SessionEntry.AssistantMessage).text)
                        if (mode in setOf("crash-close", "rollback-close")) {
                            assertFailsWith<IllegalStateException> { first.closeExecution(sent.sessionId) }
                            if (mode == "rollback-close") {
                                assertTrue(log.entries(agent, sent.sessionId).none { it is SessionEntry.Notice && it.code == "execution_interrupted" || it is SessionEntry.RunEnded })
                                assertFalse(recovery.load().single().closed)
                                assertEquals(text, (recovery.load().single().draft.single() as SessionEntry.AssistantMessage).text)
                                assertNotNull(recovery.load().single().remoteCursor)
                                first.closeExecution(sent.sessionId)
                            }
                        } else first.closeExecution(sent.sessionId)
                        runCurrent()
                        val entries = log.entries(agent, sent.sessionId)
                        assertTrue(entries.filterIsInstance<SessionEntry.RunEnded>().single().outcome is RunEndOutcome.Failed)
                        val notice = entries.filterIsInstance<SessionEntry.Notice>().single { it.code == "execution_interrupted" }
                        assertEquals(text, (notice.draft.single() as SessionEntry.AssistantMessage).text)
                        assertTrue(entries.none { it is SessionEntry.AssistantMessage })
                        assertTrue(recovery.load().single().draft.isEmpty())
                        assertTrue(recovery.load().single().closed)
                        assertNull(recovery.load().single().remoteCursor)
                        scope.cancel(); runCurrent()
                        val replacement = RecoveringSource().apply {
                            history += source.history
                            history += SessionChange.Entry(history.size, SessionEntry.AssistantMessage(text, "answer"), "remote")
                            history += SessionChange.Entry(history.size, SessionEntry.RunEnded("remote", RunEndOutcome.Completed), "remote")
                            receiptAvailable = true
                        }
                        val restarted = ExternalFixture(registry, RemoteExecutionFactory(replacement).withToolFreeFixture(), backgroundScope, log, recovery)
                        restarted.reload()
                        repeat(2) { restarted.recover() }
                        assertEquals(SessionError.CannotResume, either { restarted.resume(sent.sessionId) }.leftOrNull())
                        replacement.snapshot(); runCurrent()
                        assertTrue(log.entries(agent, sent.sessionId).none { it is SessionEntry.AssistantMessage })
                        assertTrue(restarted.pendingRemoteRuns(sent.sessionId).isEmpty())
                        assertEquals(listOf(notice), log.entries(agent, sent.sessionId).filterIsInstance<SessionEntry.Notice>().filter { it.code in setOf("execution_interrupted", "remote_output_unconfirmed") })
                        assertEquals(1, log.entries(agent, sent.sessionId).filterIsInstance<SessionEntry.RunEnded>().size)
                        return@with
                    }
                    if (mode == "loss" || mode == "loss-resume") {
                        source.updates.close(); runCurrent()
                        assertTrue(recovery.load().single().remoteCursor!!.lost)
                    }
                    val terminal = SessionChange.Entry(source.history.size, SessionEntry.RunEnded("remote", RunEndOutcome.Completed), "remote")
                    if (beforeReceipt) {
                        source.delta(terminal); runCurrent()
                        assertTrue(log.entries(agent, sent.sessionId).none { it is SessionEntry.AssistantMessage })
                        source.sendGate!!.complete(Unit); runCurrent()
                        assertTrue(recovery.load().single().draft.isEmpty())
                        val outcome = log.entries(agent, sent.sessionId).filterIsInstance<SessionEntry.RunEnded>().single().outcome
                        if (unconfirmed) assertTrue(outcome is RunEndOutcome.Failed) else assertEquals(RunEndOutcome.Completed, outcome)
                    } else {
                        assertTrue(log.entries(agent, sent.sessionId).none { it is SessionEntry.RunEnded })
                    }
                    if (mode == "loss-resume") {
                        source.updates = Channel(Channel.UNLIMITED)
                        assertNull(either { first.resume(sent.sessionId) }.leftOrNull())
                        source.history += terminal
                        source.snapshot(); runCurrent()
                        val entries = log.entries(agent, sent.sessionId)
                        assertEquals("hello", entries.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
                        val ended = entries.filterIsInstance<SessionEntry.RunEnded>().single()
                        assertEquals(sent.runId.value, ended.runId)
                        assertEquals(RunEndOutcome.Completed, ended.outcome)
                        assertTrue(first.pendingRemoteRuns(sent.sessionId).isEmpty())
                        return@with
                    }
                    scope.cancel(); runCurrent()
                    val replacement = RecoveringSource().apply {
                        history += source.history
                        if (!beforeReceipt) history += terminal
                        receiptAvailable = true
                    }
                    val restarted = ExternalFixture(registry, RemoteExecutionFactory(replacement).withToolFreeFixture(), backgroundScope, log, recovery)
                    restarted.reload()
                    repeat(2) { restarted.recover() }
                    log.recoverOrphanedToolCalls(restarted::pendingRemoteRuns, restarted::owns)
                    if (!beforeReceipt) assertTrue(log.entries(agent, sent.sessionId).none { it is SessionEntry.RunEnded })
                    assertNull(either { restarted.resume(sent.sessionId) }.leftOrNull())
                    replacement.snapshot(); runCurrent()
                    val entries = log.entries(agent, sent.sessionId)
                    if (unconfirmed) {
                        assertTrue(entries.none { it is SessionEntry.AssistantMessage })
                        val notice = entries.filterIsInstance<SessionEntry.Notice>().single { it.code == "remote_output_unconfirmed" }
                        assertEquals("hello", (notice.draft.single() as SessionEntry.AssistantMessage).text)
                    } else assertEquals("hello", entries.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
                    val ended = entries.filterIsInstance<SessionEntry.RunEnded>().single()
                    assertEquals(sent.runId.value, ended.runId)
                    if (unconfirmed) assertTrue(ended.outcome is RunEndOutcome.Failed) else assertEquals(RunEndOutcome.Completed, ended.outcome)
                    assertTrue(entries.filterIsInstance<SessionEntry.Notice>().none { it.code in setOf("execution_interrupted", "commit_conflict") || !unconfirmed && it.code == "remote_output_unconfirmed" })
                    assertTrue(recovery.load().single().remoteCursor!!.submissions.getValue("admission").terminal)
                    assertFalse(recovery.load().single().remoteCursor!!.lost)
                    assertTrue(recovery.load().single().draft.isEmpty())
                    restarted.close()
                } finally { scope.cancel(); database.close(); directory.deleteRecursively() }
            }
        }
    }
}
