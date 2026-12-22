package kinuvo.harness.remote

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlin.test.*

private class ReducerFixture {
    val source = SessionId("source")
    var cursor = RemoteCursor(source)
    val commits = mutableListOf<RemoteCommit>()
    val events = mutableListOf<HarnessEvent>()
    fun apply(transition: RemoteTransition) { cursor = transition.cursor; commits += transition.commits; events += transition.events }
    fun admit(id: String = "submission", run: String = "local") = apply(RemoteReducer(cursor).admit(id, RunId(run)))
    fun receipt(receipt: RemoteReceipt = RemoteReceipt("remote", false)) = apply(RemoteReducer(cursor).receipt("submission", receipt))
    fun entry(entry: SessionEntry, run: String? = "remote") = apply(RemoteReducer(cursor).change(source, SessionChange.Entry(cursor.position, entry, run)))
    fun event(index: Int, event: AgUiEvent, run: String = "remote") = apply(RemoteReducer(cursor).change(source, SessionChange.Run(event, run, index)))
    fun start() = event(0, AgUiEvent.RunStarted(source.value, "remote"))
    fun end() = entry(SessionEntry.RunEnded("remote", RunEndOutcome.Completed))
    fun reset() {
        val snapshot = SessionSnapshot(cursor.position, cursor.position, emptyList(), run = listOf(SessionChange.Run(AgUiEvent.RunStarted(source.value, "remote"), "remote", 0)))
        apply(RemoteReducer(cursor).beginSnapshot(source, snapshot))
        apply(RemoteReducer(cursor).snapshot(source, snapshot))
    }
    fun restart() { cursor = ProtocolJson.decodeFromString(RemoteCursor.serializer(), ProtocolJson.encodeToString(RemoteCursor.serializer(), cursor)) }
}

val RemoteReducerTest by testSuite {
    test("commits and events arriving before their receipt correlate after a durable restart") {
        val f = ReducerFixture()
        f.admit(); f.start()
        f.event(1, AgUiEvent.TextMessageContent("answer", "hello"))
        f.entry(SessionEntry.AssistantMessage("hello", "answer")); f.end()
        assertTrue(f.commits.isEmpty()); assertTrue(f.events.isEmpty())
        f.restart(); f.receipt()
        assertTrue(f.events.none { it is HarnessEvent.Output })
        assertEquals(2, f.commits.flatMap { it.entries }.size)
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
        f.receipt(); f.reset()
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
    }
    test("fixed cutoff catch up spans more than the retired history window through repeated resets") {
        val f = ReducerFixture(); f.admit(); f.receipt()
        val snapshot = SessionSnapshot(950, 1000, emptyList())
        f.apply(RemoteReducer(f.cursor).beginSnapshot(f.source, snapshot))
        repeat(999) { f.entry(SessionEntry.AssistantMessage("$it", "$it")) }
        f.end()
        f.apply(RemoteReducer(f.cursor).snapshot(f.source, snapshot))
        repeat(4) { f.reset(); f.restart() }
        assertEquals(1000, f.cursor.position)
        assertEquals(999, f.commits.flatMap { it.entries }.filterIsInstance<SessionEntry.AssistantMessage>().size)
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
    }
    test("idle before or after a queued receipt never completes a submission") {
        val f = ReducerFixture(); f.admit()
        f.apply(RemoteReducer(f.cursor).change(f.source, SessionChange.Item(AgentEvent.Idle)))
        f.receipt(RemoteReceipt("queued", true)); f.reset()
        f.apply(RemoteReducer(f.cursor).change(f.source, SessionChange.Item(AgentEvent.Idle)))
        assertTrue(f.events.none { it is HarnessEvent.TurnTerminal })
        f.entry(SessionEntry.UserMessage("input", submissionId = "submission"), "consuming")
        f.entry(SessionEntry.RunEnded("consuming", RunEndOutcome.Completed), "consuming")
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
    }
    test("queued cancellation and delivery failure settle once without a run") {
        for (outcome in listOf("Cancelled", "Failed")) {
            val f = ReducerFixture(); f.admit(); f.receipt(RemoteReceipt("queued", true))
            val receipt = RemoteReceipt("queued", true, outcome = outcome, reason = "delivery failed")
            f.receipt(receipt); f.restart(); f.receipt(receipt)
            assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
        }
    }
    test("receipt consumption wins over an older send response") {
        val f = ReducerFixture(); f.admit()
        f.receipt(RemoteReceipt("queued", true, "consuming", "Consumed"))
        f.receipt(RemoteReceipt("queued", true))
        f.entry(SessionEntry.RunEnded("consuming", RunEndOutcome.Completed), "consuming")
        assertFalse(f.cursor.lost)
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
    }
    test("source and receiver restarts keep committed output and event indices") {
        val f = ReducerFixture(); f.admit(); f.receipt(); f.start()
        f.event(1, AgUiEvent.TextMessageContent("answer", "hello"))
        f.entry(SessionEntry.AssistantMessage("hello", "answer"))
        f.restart(); f.reset()
        f.event(1, AgUiEvent.TextMessageContent("answer", "hello"))
        f.end(); f.restart(); f.reset()
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.Output>().size)
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
        assertEquals(1, f.commits.flatMap { it.entries }.filterIsInstance<SessionEntry.AssistantMessage>().size)
    }
    test("fences reject another Session and drop unrelated runs and duplicate event indices") {
        val f = ReducerFixture(); f.admit(); f.receipt()
        f.apply(RemoteReducer(f.cursor).change(SessionId("other"), SessionChange.Entry(0, SessionEntry.AssistantMessage("bad", "bad"), "remote")))
        f.event(55, AgUiEvent.TextMessageContent("bad", "bad"), "other")
        f.start(); f.start(); f.event(1, AgUiEvent.TextMessageContent("ok", "ok"))
        assertFalse(f.cursor.lost); assertEquals(0, f.cursor.position)
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.Output>().size)
    }
    test("a late abandoned run seen mid-way while the next submission awaits its receipt does not lose the binding") {
        val f = ReducerFixture()
        f.admit("wait", "local-wait")
        f.apply(RemoteReducer(f.cursor).abandoned("wait"))
        f.admit("permission", "local-permission")
        f.event(1, AgUiEvent.TextMessageContent("late", "late"), "late")
        assertFalse(f.cursor.lost)
        f.apply(RemoteReducer(f.cursor).receipt("permission", RemoteReceipt("permission", false)))
        f.event(0, AgUiEvent.RunStarted(f.source.value, "permission"), "permission")
        f.event(2, AgUiEvent.TextMessageContent("late", "later"), "late")
        assertFalse(f.cursor.lost)
        assertTrue(f.events.filterIsInstance<HarnessEvent.Lost>().isEmpty())
    }
    test("our own run first seen mid-way before its receipt is ignored, and its next event once the receipt arrives loses the binding") {
        val f = ReducerFixture()
        f.admit("permission", "local-permission")
        f.event(1, AgUiEvent.TextMessageContent("early", "early"), "permission")
        assertFalse(f.cursor.lost)
        f.apply(RemoteReducer(f.cursor).receipt("permission", RemoteReceipt("permission", false)))
        f.event(2, AgUiEvent.TextMessageContent("early", "next"), "permission")
        assertTrue(f.cursor.lost)
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.Lost>().size)
    }
    test("a run event gap loses the binding once") {
        val f = ReducerFixture(); f.admit(); f.receipt(); f.start()
        f.event(9, AgUiEvent.TextMessageContent("answer", "lost"))
        f.apply(RemoteReducer(f.cursor).lost("again")); f.reset()
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.Lost>().size)
    }
    test("rewritten or shortened history loses instead of replaying") {
        for (rewrite in listOf<Long?>(null, 1)) {
            val f = ReducerFixture(); f.admit(); f.receipt(); f.reset()
            f.entry(SessionEntry.AssistantMessage("saved", "saved"))
            val snapshot = SessionSnapshot(0, if (rewrite == null) 0 else 1, emptyList(), rewrite = rewrite)
            repeat(3) { f.apply(RemoteReducer(f.cursor).beginSnapshot(f.source, snapshot)) }
            assertTrue(f.cursor.lost)
            assertEquals(1, f.events.filterIsInstance<HarnessEvent.Lost>().size)
        }
    }
    test("source loss and answer races are idempotent") {
        val f = ReducerFixture(); f.admit(); f.receipt()
        val id = InteractionId("question")
        repeat(2) { f.apply(RemoteReducer(f.cursor).change(f.source, SessionChange.Item(AgentEvent.InteractionResolved(id)))) }
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.Output>().size)
        repeat(3) { f.apply(RemoteReducer(f.cursor).change(f.source, SessionChange.Item(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost)))) }
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.Lost>().size)
    }
    test("unconfirmed live output is preserved before one failed terminal") {
        val f = ReducerFixture(); f.admit(); f.receipt(); f.start()
        f.event(1, AgUiEvent.TextMessageContent("answer", "draft")); f.end()
        assertEquals("draft", f.commits.flatMap { it.entries }.filterIsInstance<SessionEntry.Notice>().single().draft.filterIsInstance<SessionEntry.AssistantMessage>().single().text)
        assertTrue(f.events.filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome is RunEndOutcome.Failed)
    }
    test("a late receipt seals buffered output without publishing it again") {
        val f = ReducerFixture(); f.admit(); f.start()
        f.event(1, AgUiEvent.TextMessageContent("answer", "draft")); f.end()
        f.restart(); f.receipt()
        val notice = f.commits.flatMap { it.entries }.filterIsInstance<SessionEntry.Notice>().single()
        assertEquals("remote_output_unconfirmed", notice.code)
        assertEquals("draft", (notice.draft.single() as SessionEntry.AssistantMessage).text)
        assertTrue(f.events.none { it is HarnessEvent.Output })
        assertTrue(f.events.filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome is RunEndOutcome.Failed)
        f.restart(); f.receipt(); f.reset()
        assertEquals(1, f.commits.flatMap { it.entries }.filterIsInstance<SessionEntry.Notice>().size)
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
    }
    test("continuation output belongs to the admitted run and is confirmed by its committed history") {
        val f = ReducerFixture(); f.admit(); f.receipt(); f.start()
        f.event(1, AgUiEvent.RunFinished("source", "remote"))
        f.event(0, AgUiEvent.RunStarted("source", "remote~1"), "remote~1")
        f.event(1, AgUiEvent.TextMessageContent("answer", "continued"), "remote~1")
        f.entry(SessionEntry.AssistantMessage("continued", "answer"))
        f.end()
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.Output>().size)
        assertEquals(RunEndOutcome.Completed, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome)
    }
    test("continuation fragments accumulate by identity in the draft and terminal Notice") {
        val f = ReducerFixture(); f.admit(); f.receipt(); f.start()
        f.event(1, AgUiEvent.TextMessageContent("answer", "hello"))
        f.event(2, AgUiEvent.ReasoningMessageContent("thought", "think"))
        f.event(3, AgUiEvent.RunFinished("source", "remote"))
        f.restart()
        f.event(0, AgUiEvent.RunStarted("source", "remote~1"), "remote~1")
        f.event(1, AgUiEvent.TextMessageContent("answer", " world"), "remote~1")
        f.event(2, AgUiEvent.ReasoningMessageContent("thought", " more"), "remote~1")
        val draft = listOf(SessionEntry.AssistantMessage("hello world", "remote:source:answer"),
            SessionEntry.Reasoning("think more", messageId = "remote:source:thought"))
        assertEquals(draft, f.cursor.draft)
        f.end()
        val notice = f.commits.flatMap { it.entries }.filterIsInstance<SessionEntry.Notice>().single()
        assertEquals(draft, notice.draft)
        assertTrue(f.cursor.draft.isEmpty())
        f.restart(); f.receipt(); f.reset()
        assertEquals(1, f.commits.flatMap { it.entries }.filterIsInstance<SessionEntry.Notice>().size)
        assertEquals(1, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().size)
    }
    test("a reset run buffer cannot recreate output already confirmed during catch up") {
        val f = ReducerFixture(); f.admit(); f.receipt()
        f.entry(SessionEntry.AssistantMessage("saved", "answer"))
        f.start(); f.event(1, AgUiEvent.TextMessageContent("answer", "saved"))
        f.end()
        assertTrue(f.events.none { it is HarnessEvent.Output })
        assertEquals(RunEndOutcome.Completed, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome)
    }
    test("a source Notice confirms its mapped draft without creating another unconfirmed Notice") {
        val f = ReducerFixture(); f.admit(); f.receipt(); f.start()
        f.event(1, AgUiEvent.TextMessageContent("answer", "draft"))
        f.entry(SessionEntry.Notice("notice", "source_cancelled", "cancelled", listOf(SessionEntry.AssistantMessage("draft", "answer"))))
        f.entry(SessionEntry.RunEnded("remote", RunEndOutcome.Cancelled))
        val notice = f.commits.flatMap { it.entries }.filterIsInstance<SessionEntry.Notice>().single()
        assertEquals("remote:source:notice", notice.id)
        assertEquals("remote:source:answer", (notice.draft.single() as SessionEntry.AssistantMessage).messageId)
        assertEquals(RunEndOutcome.Cancelled, f.events.filterIsInstance<HarnessEvent.TurnTerminal>().single().outcome)
    }
}
