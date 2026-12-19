package kinuvo.server

import arrow.core.raise.context.either
import kinuvo.protocol.session.HistoryRangeParams
import kinuvo.protocol.session.SessionError
import kinuvo.testing.testClock

import kinuvo.sources.Sources
import kinuvo.sources.system
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.server.store.Store
import kinuvo.protocol.session.QueuedMessage
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.LiveState
import kinuvo.protocol.session.SUB_AGENT_TAKEN
import kinuvo.protocol.session.SubAgentState
import kinuvo.protocol.session.SubAgentStatus
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.session.withWrittenAt
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionUpdate
import kinuvo.protocol.ProtocolJson
import kinuvo.server.execution.executionSnapshot
import kinuvo.server.storage.SessionCommitConflict
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionParent
import kinuvo.protocol.session.ToolCallId
import kinuvo.protocol.session.RunId
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.routine.RoutineRef
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kinuvo.protocol.session.SessionStatus
import kotlin.test.assertEquals
import kotlin.test.assertFalse

val SessionLogTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a write cancelled once the store has committed it still counts its entries") {
        val fixture = RuntimeFixture()
        val committed = CompletableDeferred<Unit>()
        val slow = object : Store by fixture.store {
            override suspend fun appendAll(agentId: AgentId, sessionId: SessionId, entries: List<SessionEntry>): List<SessionEntry> =
                fixture.store.appendAll(agentId, sessionId, entries).also { committed.complete(Unit); yield() }
        }
        val log = SessionLog(slow, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        val updates = mutableListOf<SessionChange>()
        log.subscribe(agent, id, 1, 3, { updates += it.change; true })
        val write = async(start = CoroutineStart.UNDISPATCHED) { runCatching { log.appendAll(agent, id, listOf(SessionEntry.UserMessage("kept"))) } }
        committed.await()
        write.cancel()
        write.join()
        log.append(agent, id, SessionEntry.UserMessage("next"))
        val total = fixture.store.entryCount(agent, id)
        assertEquals(listOf(total - 2, total - 1), updates.filterIsInstance<SessionChange.Entry>().map { it.seq })
    }
    test("range recovers a gap beyond the catch up window at a fixed cutoff") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, snapshotEntryBytes = 200, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        log.appendAll(agent, id, List(25) { SessionEntry.UserMessage("$it") })
        val updates = mutableListOf<SessionChange>()
        log.subscribe(agent, id, 1, 3, { updates += it.change; true })
        val snapshot = (updates.first() as SessionChange.Snapshot).snapshot
        assertTrue(snapshot.firstSeq > 1)
        log.append(agent, id, SessionEntry.UserMessage("beyond cutoff"))
        var after = 1
        val recovered = mutableListOf<SessionChange.Entry>()
        while (after < snapshot.seq) {
            val params = HistoryRangeParams(agent, id, after, snapshot.seq, snapshot.rewrite, 4)
            val page = either { log.historyRange(params) }.getOrNull()!!
            assertTrue(page.entries.size <= 4)
            assertEquals(after, page.entries.first().seq)
            recovered += page.entries
            after = page.next
        }
        assertFailsWith<IllegalArgumentException> {
            either { log.historyRange(HistoryRangeParams(AgentId("foreign"), id, 0, snapshot.seq, snapshot.rewrite)) }
        }
        assertEquals((1 until snapshot.seq).toList(), recovered.map { it.seq })
        assertEquals(List(25) { "$it" }, recovered.map { (it.entry as SessionEntry.UserMessage).text })
        assertTrue(either { log.historyRange(HistoryRangeParams(agent, id, after, snapshot.seq, snapshot.rewrite)) }.getOrNull()!!.entries.isEmpty())
    }

    test("range rejects rewritten history even when the clock did not advance") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        log.appendAll(agent, id, List(5) { SessionEntry.UserMessage("$it") })
        log.discard(agent, id, setOf(1))
        val snapshot = (log.capture(agent, id).first() as SessionChange.Snapshot).snapshot
        val params = HistoryRangeParams(agent, id, 0, snapshot.seq, snapshot.rewrite, 2)
        val first = either { log.historyRange(params) }.getOrNull()!!
        log.discard(agent, id, setOf(2))
        assertTrue(either { log.historyRange(params.copy(after = first.next)) }.leftOrNull() is SessionError.Conflict)
        assertTrue(either { log.historyRange(params.copy(after = snapshot.seq + 1)) }.leftOrNull() is SessionError.Invalid)
        assertTrue(either { log.historyRange(params.copy(after = -1)) }.leftOrNull() is SessionError.Invalid)
        assertTrue(either { log.historyRange(params.copy(limit = MAX_PAGE + 1)) }.leftOrNull() is SessionError.Invalid)
        assertTrue(either { log.historyRange(params.copy(cutoff = snapshot.seq + 1)) }.leftOrNull() is SessionError.Conflict)
    }

    test("live commits and snapshot pages expose the stored attribution and identical run envelopes") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, snapshotEntryBytes = 100, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        val changes = mutableListOf<SessionChange>()
        log.subscribe(agent, id, null, 100, { changes += it.change; true })
        log.appendAll(agent, id, listOf(SessionEntry.RunStarted("r", "user", "builtin"), SessionEntry.UserMessage("in run")))
        log.publish(agent, id, AgentEvent.RunStarted(RunId("r")))
        repeat(5) { log.publish(agent, id, AgentEvent.TextMessageContent("m", "$it")) }
        val committed = changes.filterIsInstance<SessionChange.Entry>()
        assertTrue(committed.all { it.runId == "r" })
        val streamed = changes.filterIsInstance<SessionChange.Run>()
        assertEquals(streamed.indices.toList(), streamed.map { it.index })
        assertTrue(streamed.all { it.runId == "r" })
        val captured = log.capture(agent, id)
        val snapshot = (captured.first() as SessionChange.Snapshot).snapshot
        val continued = captured.filterIsInstance<SessionChange.Continued>()
        assertEquals(streamed, snapshot.run + continued.flatMap { it.run })
        assertEquals(listOf(null, "r", "r"), snapshot.entryRunIds + continued.flatMap { it.entryRunIds })
    }

    test("superseded and resumed wire runs each have their own consecutive indices") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        val changes = mutableListOf<SessionChange>()
        log.subscribe(agent, id, null, 100, { changes += it.change; true })
        log.publish(agent, id, AgentEvent.RunStarted(RunId("old")))
        log.publish(agent, id, AgentEvent.TextMessageContent("m", "old"))
        log.publish(agent, id, AgentEvent.RunStarted(RunId("new")))
        log.publish(agent, id, AgentEvent.InteractionRequested(PendingInteraction.Unsupported(InteractionId("q"), "Answer")))
        log.publish(agent, id, AgentEvent.InteractionResolved(InteractionId("q"), true))
        log.publish(agent, id, AgentEvent.TextMessageContent("m2", "new"))
        val runs = changes.filterIsInstance<SessionChange.Run>().groupBy { it.runId }
        assertEquals(listOf("old", "new", "new~1"), runs.keys.toList())
        runs.forEach { (runId, events) ->
            assertEquals(events.indices.toList(), events.map { it.index })
            assertEquals(runId, (events.first().event as AgUiEvent.RunStarted).runId)
        }
        assertTrue(runs.getValue("old").last().event is AgUiEvent.RunError)
        assertTrue((runs.getValue("new").last().event as AgUiEvent.RunFinished).outcome is RunOutcome.Interrupted)
        val snapshot = (log.capture(agent, id).first() as SessionChange.Snapshot).snapshot
        assertEquals(runs.getValue("new~1"), snapshot.run)
    }

    test("deleting parent rescans for children created while stopping") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val parent = log.createSession(agent, "")
        val deleting = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        log.onDelete = { _, id ->
            if (id == parent.id) {
                deleting.complete(Unit)
                stopped.await()
            }
        }
        val deletion = async { log.deleteSession(agent, parent.id) }
        withTimeout(1000) { deleting.await() }
        log.createChild(agent, SessionParent(agent, parent.id, ToolCallId("concurrent"), 1))
        stopped.complete(Unit)
        withTimeout(1000) { deletion.await() }
        assertTrue(log.sessions(agent).isEmpty())
    }

    test("inbox details survive reopening the store") {
        val home = TestHome()
        val agent = home.agent.id
        val log = SessionLog(home.store, clock = testClock)
        val id = log.createSession(agent, "").id
        log.updateDetails(agent, id, title = "Saved", favorite = true, settled = true)
        assertTrue(SessionLog(home.reopenedStore(), clock = testClock).page(agent, null, 10).sessions.single().settled)

        val run = RunId("run")
        log.publish(agent, id, AgentEvent.RunStarted(run))
        assertFalse(log.session(agent, id).settled)
        log.updateDetails(agent, id, settled = true)
        val interaction = PendingInteraction.Unsupported(InteractionId("question"), "Waiting")
        log.publish(agent, id, AgentEvent.InteractionRequested(interaction))
        assertFalse(log.session(agent, id).settled)
        log.updateDetails(agent, id, settled = true)
        log.append(agent, id, SessionEntry.AssistantMessage("Finished"))
        log.publish(agent, id, AgentEvent.RunFinished(run))

        val reopened = SessionLog(home.reopenedStore(), clock = testClock)
        val unread = reopened.page(agent, null, 10).sessions.single()
        assertTrue(unread.unread)
        assertTrue(unread.settled)
        assertTrue(unread.favorite)
        assertEquals("Saved", unread.title)
        reopened.updateDetails(agent, id, seen = true)
        assertFalse(SessionLog(home.reopenedStore(), clock = testClock).page(agent, null, 10).sessions.single().unread)
    }

    test("only reporting routine runs mark the session unread") {
        val log = SessionLog(RuntimeFixture().store, clock = testClock)
        val agent = AgentId("test")
        val routine = RoutineRef("routine", "Routine")
        val id = log.createSession(agent, "", routine).id
        for (reports in listOf(true, false)) {
            val run = RunId("run-$reports")
            log.publish(agent, id, AgentEvent.RunStarted(run))
            log.append(agent, id, SessionEntry.UserMessage("Run", routine))
            log.append(agent, id, SessionEntry.AssistantMessage("Interim text"))
            log.append(agent, id, SessionEntry.Outcome(reports, ""))
            log.publish(agent, id, AgentEvent.RunFinished(run))
            assertEquals(reports, log.page(agent, null, 10, routine.id).sessions.single().unread)
            log.updateDetails(agent, id, seen = true)
        }
    }

    test("first chat page counts settled sessions across pages") {
        val log = SessionLog(RuntimeFixture().store, clock = testClock)
        val agent = AgentId("test")
        val routine = RoutineRef("routine", "Routine")
        repeat(2) {
            val id = log.createSession(agent, "").id
            log.updateDetails(agent, id, settled = true)
        }
        val routineOnly = log.createSession(agent, "", routine).id
        log.updateDetails(agent, routineOnly, settled = true)
        val hidden = log.createSession(agent, "").id
        log.append(agent, hidden, SessionEntry.Details(hidden = true, settled = true))
        val favorite = log.createSession(agent, "").id
        log.updateDetails(agent, favorite, settled = true)
        log.updateDetails(agent, favorite, favorite = true)

        val first = log.page(agent, null, 1)
        assertEquals(2, first.settledCount)
        assertTrue(first.favorites.single().settled)
        assertTrue(first.hasMore)
        assertEquals(0, log.page(agent, first.sessions.single().id.value, 1).settledCount)
        assertEquals(2, log.page(agent, null, 1, routine.id).settledCount)
    }

    test("a wait marker for an older child turn leaves the newest turn in live state and snapshots") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        val older = SubAgentState(SessionId("child"), agent, ToolCallId("call"), "work", SubAgentStatus.Completed, "done", turnId = "old")
        val newer = older.copy(status = SubAgentStatus.Running, result = null, turnId = "new")
        log.append(agent, id, SessionEntry.Notice("child-1", "sub_agent", "", child = older))
        log.append(agent, id, SessionEntry.Notice("child-2", "sub_agent", "", child = newer))
        log.append(agent, id, SessionEntry.Notice("taken", SUB_AGENT_TAKEN, "", child = older.copy(result = null)))
        val received = mutableListOf<SessionChange>()
        log.subscribe(agent, id, null, 100, SessionLog.Subscriber { received += it.change; true })
        assertEquals("new", (received.first() as SessionChange.Snapshot).snapshot.state.children.getValue(SessionId("child")).turnId)
        val live = log.entries(agent, id).fold(LiveState()) { state, entry -> state.on(entry) }
        assertEquals("new", live.children.getValue(SessionId("child")).turnId)
    }

    test("a page larger than one frame arrives as a snapshot then entries") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val id = log.createSession(fixture.agent.id, "").id
        val texts = List(8) { i -> "$i".repeat(2 * 1024 * 1024) }
        texts.forEach { log.append(fixture.agent.id, id, SessionEntry.UserMessage(it)) }
        val received = mutableListOf<SessionChange>()
        log.subscribe(fixture.agent.id, id, null, 100, object : SessionLog.Subscriber {
            override fun offer(update: SessionUpdate): Boolean { received += update.change; return true }
        })
        val snapshot = (received.first() as SessionChange.Snapshot).snapshot
        val rest = received.drop(1).map { it as SessionChange.Continued }
        assertTrue(snapshot.entries.isNotEmpty() && rest.isNotEmpty())
        assertEquals(snapshot.firstSeq + snapshot.entries.size, rest.first().firstSeq)
        assertEquals(texts, (snapshot.entries + rest.flatMap { it.entries }).filterIsInstance<SessionEntry.UserMessage>().map { it.text })
        received.forEach { assertTrue(ProtocolJson.encodeToString(SessionChange.serializer(), it).length < 15 * 1024 * 1024) }
    }

    test("an active run too large for one frame replays as snapshot then run frames") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        log.publish(agent, id, AgentEvent.RunStarted(RunId("run")))
        val deltas = List(8) { i -> "$i".repeat(2 * 1024 * 1024) }
        deltas.forEach { log.publish(agent, id, AgentEvent.TextMessageContent("m", it)) }
        val received = mutableListOf<SessionChange>()
        log.subscribe(agent, id, null, 100, object : SessionLog.Subscriber {
            override fun offer(update: SessionUpdate): Boolean { received += update.change; return true }
        })
        val snapshot = (received.first() as SessionChange.Snapshot).snapshot
        val rest = received.drop(1).flatMap { (it as SessionChange.Continued).run }
        assertTrue(snapshot.run.isNotEmpty() && rest.isNotEmpty(), "run ${snapshot.run.size} rest ${rest.size}")
        val replayed = (snapshot.run + rest).map { it.event }.filterIsInstance<AgUiEvent.TextMessageContent>().map { it.delta }
        assertEquals(deltas, replayed)
        received.forEach { assertTrue(ProtocolJson.encodeToString(SessionChange.serializer(), it).encodeToByteArray().size < 15 * 1024 * 1024) }
        assertEquals(deltas.joinToString(""), log.executionSnapshot(agent, id).messages.single { it.id == "assistant:m" }.text)
    }

    test("an overflow of many small items replays as a few frames entries first") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, snapshotEntryBytes = 4 * 1024, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        repeat(3000) { log.append(agent, id, SessionEntry.UserMessage("entry $it")) }
        log.publish(agent, id, AgentEvent.RunStarted(RunId("run")))
        repeat(3000) { log.publish(agent, id, AgentEvent.TextMessageContent("m", "d$it ")) }
        val received = mutableListOf<SessionChange>()
        log.subscribe(agent, id, null, 5000, SessionLog.Subscriber { received += it.change; true })
        assertTrue(received.size < 1024, "${received.size} frames")
        val continued = received.drop(1).map { it as SessionChange.Continued }
        val firstRun = continued.indexOfFirst { it.run.isNotEmpty() }
        assertTrue(continued.take(firstRun).all { it.entries.isNotEmpty() } && continued.drop(firstRun).all { it.entries.isEmpty() })
        val snapshot = (received.first() as SessionChange.Snapshot).snapshot
        assertEquals(List(3000) { "entry $it" }, (snapshot.entries + continued.flatMap { it.entries }).filterIsInstance<SessionEntry.UserMessage>().map { it.text })
        assertEquals(List(3000) { "d$it " }, (snapshot.run + continued.flatMap { it.run }).map { it.event }.filterIsInstance<AgUiEvent.TextMessageContent>().map { it.delta })
    }

    test("an interrupted run stays buffered until its execution ends") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        val run = RunId("run")
        log.publish(agent, id, AgentEvent.RunStarted(run))
        log.publish(agent, id, AgentEvent.InteractionRequested(PendingInteraction.Unsupported(InteractionId("q"), "Question")))
        val buffered = log.capture(agent, id).filterIsInstance<SessionChange.Snapshot>().single().snapshot.run
        assertTrue(buffered.first().event is AgUiEvent.RunStarted)
        assertTrue((buffered.last().event as AgUiEvent.RunFinished).outcome is RunOutcome.Interrupted)
        log.stopping(id)
        log.publish(agent, id, AgentEvent.RunFinished(run, cancelled = true))
        assertTrue(log.capture(agent, id).filterIsInstance<SessionChange.Snapshot>().single().snapshot.run.isEmpty())
    }

    test("a capture does not see a run started after it") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val id = log.createSession(agent, "").id
        log.append(agent, id, SessionEntry.UserMessage("hi"))
        val captured = log.capture(agent, id)
        log.publish(agent, id, AgentEvent.RunStarted(RunId("run")))
        log.publish(agent, id, AgentEvent.TextMessageContent("m", "late"))
        val snapshot = (captured.single() as SessionChange.Snapshot).snapshot
        assertTrue(snapshot.run.isEmpty())
        assertTrue(log.capture(agent, id).filterIsInstance<SessionChange.Snapshot>().single().snapshot.run.isNotEmpty())
    }

    test("an execution snapshot counts an answer staged in the owning child session") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val parent = log.createSession(agent, "").id
        val child = log.createSession(agent, "").id
        val ask = PendingInteraction.Approval(InteractionId("ask"), ToolCallId("t1"), "shell", "{}")
        val other = PendingInteraction.Approval(InteractionId("other"), ToolCallId("t2"), "shell", "{}")
        for (request in listOf(ask, other)) {
            log.publish(agent, child, AgentEvent.InteractionRequested(request))
            log.publish(agent, parent, AgentEvent.InteractionRequested(request, childSessionId = child))
        }
        assertTrue(log.executionSnapshot(agent, parent).staged.isEmpty())
        log.staged(child, ask.id)
        val snapshot = log.executionSnapshot(agent, parent)
        assertEquals(setOf(ask.id), snapshot.staged)
        assertEquals(2, snapshot.pending.size)
    }

    test("an execution snapshot keeps entries past the inline budget") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val id = log.createSession(fixture.agent.id, "").id
        val texts = List(8) { i -> "$i".repeat(2 * 1024 * 1024) }
        texts.forEach { log.append(fixture.agent.id, id, SessionEntry.UserMessage(it)) }
        assertEquals(texts, log.executionSnapshot(fixture.agent.id, id).messages.map { it.text })
    }

    test("queued messages reach live subscribers and reconnect while idle") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val id = log.createSession(fixture.agent.id, "").id
        val queue = listOf(QueuedMessage("q", "waiting"))
        log.publish(fixture.agent.id, id, AgentEvent.QueueChanged(queue))
        log.append(fixture.agent.id, id, SessionEntry.UserMessage("previous"))
        val received = mutableListOf<SessionUpdate>()
        log.subscribe(fixture.agent.id, id, null, 100, object : SessionLog.Subscriber {
            override fun offer(update: SessionUpdate): Boolean { received += update; return true }
        })
        assertEquals(queue, received.map { it.change }.filterIsInstance<SessionChange.Snapshot>().single().snapshot.state.queued)
        log.publish(fixture.agent.id, id, AgentEvent.RunStarted(RunId("run")))
        log.publish(fixture.agent.id, id, AgentEvent.RunFinished(RunId("run")))
        received.clear()
        log.publish(fixture.agent.id, id, AgentEvent.QueueChanged(emptyList()))
        assertEquals(AgentEvent.QueueChanged(emptyList()), (received.single().change as SessionChange.Item).event)
    }

    test("metadata updates preserve each other") {
        val log = SessionLog(RuntimeFixture().store, clock = testClock)
        val id = log.createSession(AgentId("external"), "").id
        log.append(AgentId("external"), id, SessionEntry.UserMessage("Automatic title"))
        log.updateDetails(AgentId("external"), id, "  Saved title  ", true)
        assertEquals("Saved title", log.session(AgentId("external"), id).title)
        assertEquals("x".repeat(MAX_SESSION_TITLE), log.updateDetails(AgentId("external"), id, "x".repeat(120), null).title)
        assertEquals("Automatic title", log.updateDetails(AgentId("external"), id, "   ", null).title)
        assertEquals("Automatic title", log.updateDetails(AgentId("external"), id, null, true).title)
        assertEquals(true, log.updateDetails(AgentId("external"), id, "Renamed", null).favorite)
        val favorite = log.updateDetails(AgentId("external"), id, null, false)
        assertEquals("Renamed", favorite.title)
        assertEquals(false, favorite.favorite)
    }

    test("batch publishes once before terminal and browser cleanup precedes removal") {
        val log = SessionLog(RuntimeFixture().store) { 123L }
        val session = log.createSession(AgentId("external"), "").id
        val updates = mutableListOf<SessionUpdate>()
        log.subscribe(AgentId("external"), session, null, 100, object : SessionLog.Subscriber {
            override fun offer(update: SessionUpdate): Boolean { updates += update; return true }
        })
        updates.clear()
        log.publish(AgentId("external"), session, AgentEvent.RunStarted(RunId("run")))
        val reply = SessionEntry.AssistantMessage("reply", "reply")
        assertEquals(listOf(reply), log.appendAll(AgentId("external"), session, listOf(reply)).map { it.withWrittenAt(null) })
        assertEquals(emptyList(), log.appendAll(AgentId("external"), session, listOf(reply)).map { it.withWrittenAt(null) })
        log.publish(AgentId("external"), session, AgentEvent.RunFinished(RunId("run")))
        val committed = updates.mapNotNull { (it.change as? SessionChange.Entry)?.entry as? SessionEntry.AssistantMessage }.single()
        assertEquals(123L, committed.writtenAt)
        assertEquals(committed, log.history(AgentId("external"), session, 100, 100).map { it.entry }.filterIsInstance<SessionEntry.AssistantMessage>().single())
        assertEquals(committed, log.entries(AgentId("external"), session).filterIsInstance<SessionEntry.AssistantMessage>().single())
        val entryIndex = updates.indexOfFirst { (it.change as? SessionChange.Entry)?.entry == committed }
        val finishedIndex = updates.indexOfFirst { (it.change as? SessionChange.Run)?.event is AgUiEvent.RunFinished }
        assertTrue(entryIndex in 0 until finishedIndex)
        assertFailsWith<SessionCommitConflict> { log.appendAll(AgentId("external"), session, listOf(reply.copy(text = "conflict"))) }
        var cleaned = false
        log.onDelete = { owner, id ->
            assertEquals(AgentId("external"), owner)
            assertEquals(session, id)
            assertTrue(log.entries(owner, id).isNotEmpty())
            cleaned = true
        }
        log.deleteSession(AgentId("external"), session)
        assertTrue(cleaned)
        assertFalse(log.watched(session))
    }

    test("truncating never reuses positions and catch-up continues from them") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val session = log.createSession(agent, "").id
        log.append(agent, session, SessionEntry.UserMessage("one"))
        log.append(agent, session, SessionEntry.AssistantMessage("two"))
        val high = log.entries(agent, session).size
        log.truncate(agent, session, 1)
        val updates = mutableListOf<SessionChange>()
        val rewrite = mutableListOf<SessionChange>().also { seen -> log.subscribe(agent, session, null, 100, { seen += it.change; true }) }
            .filterIsInstance<SessionChange.Snapshot>().first().snapshot.rewrite
        log.subscribe(agent, session, high, 100, { updates += it.change; true }, rewrite)
        log.append(agent, session, SessionEntry.UserMessage("three"))
        val entries = log.entries(agent, session)
        assertEquals(high + 1, entries.size)
        assertTrue(entries.subList(1, high).all { it is SessionEntry.Discarded })
        val snapshot = (updates.first() as SessionChange.Snapshot).snapshot
        assertEquals(high, snapshot.firstSeq)
        assertEquals(SessionChange.Entry(high, entries.last()), updates.last())
    }

    test("discarded runs keep their records and bounded windows still page back to messages") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val session = log.createSession(agent, "").id
        log.append(agent, session, SessionEntry.UserMessage("keep"))
        repeat(40) { n ->
            val before = log.entries(agent, session).size
            log.appendAll(agent, session, listOf(SessionEntry.RunStarted("r$n", "routine", "kinuvo"), SessionEntry.UserMessage("silent $n"), SessionEntry.AssistantMessage("nothing"), SessionEntry.RunEnded("r$n", kinuvo.protocol.session.RunEndOutcome.Completed)))
            log.discardSilentRun(agent, session, before)
        }
        val entries = log.entries(agent, session)
        assertEquals(80, entries.count { it is SessionEntry.RunStarted || it is SessionEntry.RunEnded })
        assertTrue(entries.none { it is SessionEntry.UserMessage && it.text.startsWith("silent") })
        val updates = mutableListOf<SessionChange>()
        log.subscribe(agent, session, null, 5, { updates += it.change; true })
        val snapshot = (updates.first() as SessionChange.Snapshot).snapshot
        assertTrue(snapshot.entries.size <= 20, "window of ${snapshot.entries.size}")
        assertTrue(snapshot.firstSeq > 0)
        var before = snapshot.firstSeq
        val older = mutableListOf<SessionEntry>()
        while (before > 0 && older.none { it is SessionEntry.UserMessage }) {
            val page = log.history(agent, session, before, 5)
            assertTrue(page.size <= 20)
            older.addAll(0, page.map { it.entry }); before = page.first().seq
        }
        assertTrue(older.any { it is SessionEntry.UserMessage && it.text == "keep" })
        val unchanged = log.entries(agent, session)
        log.discardSilentRun(agent, session, unchanged.size - 2)
        assertEquals(unchanged, log.entries(agent, session))
    }

    test("a client holding a rewritten prefix gets a replacing snapshot") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val session = log.createSession(agent, "").id
        log.append(agent, session, SessionEntry.UserMessage("keep"))
        val before = log.entries(agent, session).size
        log.append(agent, session, SessionEntry.UserMessage("silent"))
        val held = log.entries(agent, session).size
        log.discardSilentRun(agent, session, before)
        val stale = mutableListOf<SessionChange>()
        log.subscribe(agent, session, held, 100, { stale += it.change; true })
        val replacing = (stale.first() as SessionChange.Snapshot).snapshot
        assertTrue(replacing.firstSeq < held)
        assertTrue(replacing.entries.none { it is SessionEntry.UserMessage && it.text == "silent" })
        val current = mutableListOf<SessionChange>()
        log.subscribe(agent, session, held, 100, { current += it.change; true }, replacing.rewrite)
        assertEquals(held, (current.first() as SessionChange.Snapshot).snapshot.firstSeq)

        repeat(100) { log.append(agent, session, SessionEntry.AssistantMessage("more $it")) }
        val far = mutableListOf<SessionChange>()
        log.subscribe(agent, session, held, 5, { far += it.change; true })
        val capped = (far.first() as SessionChange.Snapshot).snapshot
        assertTrue(capped.entries.size <= 20, "window of ${capped.entries.size}")
        assertTrue(capped.entries.none { it is SessionEntry.UserMessage && it.text == "silent" })
    }

    test("startup ends runs a restart interrupted, on either path") {
        val fixture = RuntimeFixture()
        val log = SessionLog(fixture.store, clock = testClock)
        val agent = fixture.agent.id
        val session = log.createSession(agent, "").id
        log.append(agent, session, SessionEntry.RunStarted("done", "user", "kinuvo"))
        log.append(agent, session, SessionEntry.RunEnded("done", kinuvo.protocol.session.RunEndOutcome.Completed))
        log.append(agent, session, SessionEntry.RunStarted("cut", "routine", "codex", nativeRef = "n"))
        SessionLog(fixture.store, clock = testClock).recoverOrphanedToolCalls { true }
        val ended = log.entries(agent, session).filterIsInstance<SessionEntry.RunEnded>().map { it.copy(writtenAt = null) }
        assertEquals(listOf("done", "cut"), ended.map { it.runId })
        assertEquals(kinuvo.protocol.session.RunEndOutcome.Failed("interrupted"), ended.last().outcome)
    }

    test("silent cleanup keeps settings and serializes concurrent changes") {
        withTimeout(10_000) {
            val files = RuntimeFixture().store
            val truncating = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val store = object : Store by files {
                override suspend fun tombstone(agentId: AgentId, sessionId: SessionId, positions: Set<Int>, at: Long) {
                    truncating.complete(Unit)
                    resume.await()
                    files.tombstone(agentId, sessionId, positions, at)
                }
            }
            val log = SessionLog(store, clock = testClock)
            val agent = Agent(AgentId("test"), "Test", AgentConfig())
            val session = log.createSession(agent.id, "Instructions").id
            val before = log.entries(agent.id, session)
            val first = SessionEntry.Settings(SessionSettings(model = "first"))
            val latest = SessionEntry.Settings(SessionSettings(model = "latest"))
            log.append(agent.id, session, SessionEntry.UserMessage("Check"))
            log.append(agent.id, session, first)
            val cleanup = async { log.discardSilentRun(agent.id, session, before.size) }
            truncating.await()
            val change = async(start = CoroutineStart.UNDISPATCHED) { log.append(agent.id, session, latest) }
            assertFalse(change.isCompleted)
            resume.complete(Unit)
            cleanup.await()
            change.await()
            assertEquals((before + SessionEntry.Discarded() + first + latest).map { it.withWrittenAt(null) }, log.entries(agent.id, session).map { it.withWrittenAt(null) })
            assertEquals(latest.settings, log.session(agent.id, session).settings)
        }
    }

    test("publishes keep per session order") {
        val home = TestHome()
        val log = SessionLog(home.store, clock = testClock)
        val agent = home.agent.id
        val a = log.createSession(agent, "").id
        val b = log.createSession(agent, "").id
        val seen = mutableMapOf(a to mutableListOf<String>(), b to mutableListOf<String>())
        for (id in listOf(a, b)) log.subscribe(agent, id, null, 100, object : SessionLog.Subscriber {
            override fun offer(update: SessionUpdate): Boolean {
                when (val change = update.change) {
                    is SessionChange.Run -> (change.event as? AgUiEvent.TextMessageContent)?.let { seen.getValue(id) += it.delta }
                    is SessionChange.Item -> (change.event as? AgentEvent.TextMessageContent)?.let { seen.getValue(id) += it.delta }
                    else -> Unit
                }
                return true
            }
        })
        log.publish(agent, a, AgentEvent.RunStarted(RunId("a")))
        repeat(20) {
            log.publish(agent, a, AgentEvent.TextMessageContent("m", "a$it"))
            log.publish(agent, b, AgentEvent.TextMessageContent("m", "b$it"))
        }
        log.publish(agent, a, AgentEvent.RunFinished(RunId("a")))
        val deltas = { id: SessionId -> seen.getValue(id) }
        assertEquals(List(20) { "a$it" }, deltas(a))
        assertEquals(List(20) { "b$it" }, deltas(b))
        assertEquals(SessionStatus.Idle, log.status(a))
    }

    test("publish to another agents session fails") {
        val home = TestHome()
        val log = SessionLog(home.store, clock = testClock)
        val other = home.store.createAgent("other")
        val id = log.createSession(home.agent.id, "").id
        assertFailsWith<IllegalArgumentException> { log.publish(other.id, id, AgentEvent.RunStarted(RunId("x"))) }
        log.publish(home.agent.id, id, AgentEvent.RunStarted(RunId("x")))
    }

    test("run errors and warnings are ordered entries that survive a reconnect") {
        val home = TestHome()
        val agent = home.agent.id
        val log = SessionLog(home.store, clock = testClock)
        val id = log.createSession(agent, "").id
        log.append(agent, id, SessionEntry.UserMessage("first"))
        log.publish(agent, id, AgentEvent.RunStarted(RunId("run")))
        log.publish(agent, id, AgentEvent.Warning("MCP server 'Picsart' needs sign-in"))
        log.publish(agent, id, AgentEvent.RunError(RunId("run"), "Codex request failed (200)"))
        // The next turn's own message must land after the previous turn's errors, not get stuck behind them.
        log.append(agent, id, SessionEntry.UserMessage("second"))

        val entries = log.entries(agent, id)
        val codes = entries.filterIsInstance<SessionEntry.UserMessage>().map { it.text } +
            entries.filterIsInstance<SessionEntry.Notice>().map { it.code }
        assertEquals(listOf("first", "run_error", "warning", "second").sorted(), codes.sorted())
        assertEquals(listOf("warning", "run_error"), entries.filterIsInstance<SessionEntry.Notice>().map { it.code })
        assertTrue(entries.indexOfFirst { it is SessionEntry.UserMessage && it.text == "first" } <
            entries.indexOfFirst { it is SessionEntry.Notice })
        assertTrue(entries.indexOfLast { it is SessionEntry.Notice } <
            entries.indexOfFirst { it is SessionEntry.UserMessage && it.text == "second" })

        // A reconnect subscribes fresh, from a Server that may even have restarted; the entries must still be there.
        val reopened = SessionLog(home.reopenedStore(), clock = testClock)
        assertEquals(entries.map { it.withWrittenAt(null) }, reopened.entries(agent, id).map { it.withWrittenAt(null) })
    }

    test("stopping a run clears running and any pending interaction it left behind") {
        val log = SessionLog(RuntimeFixture().store, clock = testClock)
        val agent = AgentId("test")
        val id = log.createSession(agent, "").id
        log.publish(agent, id, AgentEvent.RunStarted(RunId("run")))
        val interaction = PendingInteraction.Unsupported(InteractionId("connect"), "Needs sign-in")
        log.publish(agent, id, AgentEvent.InteractionRequested(interaction))
        assertEquals(SessionStatus.Waiting, log.status(id))

        val updates = mutableListOf<SessionUpdate>()
        log.subscribe(agent, id, 0, 100, object : SessionLog.Subscriber {
            override fun offer(update: SessionUpdate): Boolean { updates += update; return true }
        })
        updates.clear()

        // The run is cancelled rather than finishing or erroring, so no terminal event of its own ever arrives.
        log.clearIfStopped(agent, id)

        assertEquals(SessionStatus.Idle, log.status(id))
        assertEquals(listOf(AgentEvent.InteractionResolved(interaction.id), AgentEvent.Idle), updates.map { it.change }.filterIsInstance<SessionChange.Item>().map { it.event })
        assertTrue(updates.map { it.change }.filterIsInstance<SessionChange.Run>().all { (it.event as? AgUiEvent.RunFinished)?.outcome == RunOutcome.Cancelled })

        // Already-resolved (Idle) sessions are left alone: no spurious update for a run that finished normally.
        updates.clear()
        log.clearIfStopped(agent, id)
        assertTrue(updates.isEmpty())
    }

    test("recover orphaned tool calls closes out calls left running by a process restart") {
        val home = TestHome()
        val agent = home.agent.id
        val log = SessionLog(home.store, clock = testClock)
        val stuck = log.createSession(agent, "").id
        log.append(agent, stuck, SessionEntry.ToolCall(ToolCallId("mcp_login"), "mcp_login", "{}"))
        val answered = log.createSession(agent, "").id
        log.append(agent, answered, SessionEntry.ToolCall(ToolCallId("c1"), "read", "{}"))
        log.append(agent, answered, SessionEntry.ToolResult(ToolCallId("c1"), "read", "ok"))
        val external = log.createSession(agent, "").id
        log.append(agent, external, SessionEntry.ToolCall(ToolCallId("c2"), "read", "{}"))

        // A fresh process: nothing can still be running, so any call still missing its result is orphaned.
        val restarted = SessionLog(home.reopenedStore(), clock = testClock)
        restarted.recoverOrphanedToolCalls { it == external }

        val stuckResult = restarted.entries(agent, stuck).filterIsInstance<SessionEntry.ToolResult>().single()
        assertEquals(ToolCallId("mcp_login"), stuckResult.id)
        assertTrue(stuckResult.isError)

        assertEquals(1, restarted.entries(agent, answered).filterIsInstance<SessionEntry.ToolResult>().size)
        assertTrue(restarted.entries(agent, external).filterIsInstance<SessionEntry.ToolResult>().isEmpty())
    }
}
