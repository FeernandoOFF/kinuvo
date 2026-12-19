package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessEvent
import kinuvo.harness.RemoteCommit
import kinuvo.harness.RemoteCursor
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.test.runTest
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CancellationException
import kinuvo.protocol.session.RunUsage
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

val RunnerTurnTest by testSuite {
    val id = RunId("run")
    test("terminal before start wins once over duplicate late and unrelated terminals") {
        val turn = RunnerTurn(id) { error("No writes expected") }
        turn.events.emit(HarnessEvent.TurnTerminal(RunId("other"), RunEndOutcome.Cancelled))
        turn.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed))
        turn.events.emit(HarnessEvent.TurnStarted(id))
        turn.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Cancelled))
        assertEquals(RunEndOutcome.Completed, turn.seal(RunEndOutcome.Cancelled).outcome)
        turn.events.emit(HarnessEvent.Lost("late loss"))
        assertEquals(RunEndOutcome.Completed, turn.seal(RunEndOutcome.Cancelled).outcome)
    }
    test("a failed submit without any terminal is sealed once") {
        val turn = RunnerTurn(id) {}
        assertEquals(RunEndOutcome.Failed("submit failed"), turn.seal(RunEndOutcome.Failed("submit failed")).outcome)
        turn.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed))
        assertEquals(RunEndOutcome.Failed("submit failed"), turn.seal(RunEndOutcome.Completed).outcome)
        assertFailsWith<IllegalStateException> { turn.store.append(id, emptyList()) }
    }
    test("loss seals an in-flight turn without a terminal") {
        val turn = RunnerTurn(id) {}
        turn.events.emit(HarnessEvent.Lost("connection lost"))
        assertEquals(RunEndOutcome.Failed("connection lost"), turn.seal(RunEndOutcome.Completed).outcome)
        assertFailsWith<IllegalStateException> { turn.store.append(id, emptyList()) }
    }
    test("a retired generation cannot write to or terminate its replacement") {
        val writes = mutableListOf<SessionEntry>()
        val old = RunnerTurn(id) { writes += it }
        old.seal(RunEndOutcome.Cancelled)
        val next = RunnerTurn(id) { writes += it }
        old.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Failed("stale")))
        assertFailsWith<IllegalStateException> { old.store.append(id, listOf(SessionEntry.Notice("old", "test", "stale"))) }
        next.store.append(id, listOf(SessionEntry.Notice("new", "test", "current")))
        assertEquals(listOf("current"), writes.filterIsInstance<SessionEntry.Notice>().map { it.message })
        assertEquals(RunEndOutcome.Completed, next.seal(RunEndOutcome.Completed).outcome)
    }
    test("revocation releases a write suspended in the store, so a hung write never blocks the seal") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val turn = RunnerTurn(id) { entered.complete(Unit); awaitCancellation() }
            val write = async { runCatching { turn.store.append(id, emptyList()) } }
            entered.await()
            assertEquals(RunEndOutcome.Completed, turn.seal(RunEndOutcome.Completed).outcome)
            assertIs<IllegalStateException>(write.await().exceptionOrNull())
            assertFailsWith<IllegalStateException> { turn.store.append(id, emptyList()) }
        }
    }
    test("a write finished before the seal is kept, and the terminal carries the turn's usage") {
        val writes = mutableListOf<SessionEntry>()
        val turn = RunnerTurn(id) { writes += it }
        turn.store.append(id, listOf(SessionEntry.Notice("n", "test", "kept")))
        turn.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed, RunUsage(inputTokens = 3, outputTokens = 4)))
        assertEquals(1, writes.size)
        assertEquals(RunUsage(inputTokens = 3, outputTokens = 4), turn.seal(RunEndOutcome.Cancelled).usage)
    }
    test("a write cancelled by its caller is not mistaken for a revocation") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val turn = RunnerTurn(id) { entered.complete(Unit); awaitCancellation() }
            val write = async { turn.store.append(id, emptyList()) }
            entered.await()
            write.cancel()
            assertFailsWith<CancellationException> { write.await() }
            assertEquals(RunEndOutcome.Completed, turn.seal(RunEndOutcome.Completed).outcome)
        }
    }
    test("a local id the harness names maps to the run in its events and its store") {
        val writes = mutableListOf<SessionEntry>()
        val turn = RunnerTurn(id) { writes += it }
        turn.events.emit(HarnessEvent.TurnStarted(null, RunId("local")))
        turn.store.append(RunId("local"), listOf(SessionEntry.Notice("n", "test", "mapped")))
        assertFailsWith<IllegalStateException> { turn.store.append(RunId("other"), emptyList()) }
        turn.events.emit(HarnessEvent.TurnTerminal(RunId("local"), RunEndOutcome.Completed))
        assertEquals(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed), turn.seal(RunEndOutcome.Cancelled))
        assertEquals(1, writes.size)
    }
    test("a RunEnded of the run in a store write or a Remote commit is its terminal append, and a duplicate after the seal is dropped") {
        val committed = mutableListOf<RemoteCommit>()
        val port = RemotePort({ null }) { commits, _ -> committed += commits }
        val ended = SessionEntry.RunEnded(id.value, RunEndOutcome.Completed)
        val first = RunnerTurn(id, port) {}
        first.store.commitRemote(listOf(RemoteCommit(id, listOf(ended))), RemoteCursor(SessionId("s")))
        assertTrue(first.endedInLog)
        val sealed = RunnerTurn(id, port) {}
        sealed.seal(RunEndOutcome.Cancelled)
        sealed.store.commitRemote(listOf(RemoteCommit(id, listOf(ended, SessionEntry.Notice("n", "test", "kept")))), RemoteCursor(SessionId("s")))
        assertFalse(sealed.endedInLog)
        assertEquals(listOf(listOf<SessionEntry>(ended), listOf(SessionEntry.Notice("n", "test", "kept"))), committed.map { it.entries })
        val plain = RunnerTurn(id) {}
        plain.store.append(id, listOf(ended))
        assertTrue(plain.endedInLog)
    }
    test("a Remote terminal commit in flight is waited for by the seal, so the runner knows the run ended") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val committed = mutableListOf<RemoteCommit>()
            val port = RemotePort({ null }) { commits, _ -> gate.await(); committed += commits }
            val ended = SessionEntry.RunEnded(id.value, RunEndOutcome.Completed)
            val turn = RunnerTurn(id, port) {}
            val commit = async { turn.store.commitRemote(listOf(RemoteCommit(id, listOf(ended))), RemoteCursor(SessionId("s"))) }
            testScheduler.runCurrent()
            val sealing = async { turn.seal(RunEndOutcome.Cancelled) }
            testScheduler.runCurrent()
            assertFalse(sealing.isCompleted)
            gate.complete(Unit)
            commit.await()
            sealing.await()
            assertTrue(turn.endedInLog)
            assertEquals(listOf<SessionEntry>(ended), committed.flatMap { it.entries })
        }
    }
    test("a Remote terminal commit whose caller is cancelled still lands and is counted") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val committed = mutableListOf<RemoteCommit>()
            val port = RemotePort({ null }) { commits, _ -> gate.await(); committed += commits }
            val turn = RunnerTurn(id, port) {}
            val commit = async { turn.store.commitRemote(listOf(RemoteCommit(id, listOf(SessionEntry.RunEnded(id.value, RunEndOutcome.Completed)))), RemoteCursor(SessionId("s"))) }
            testScheduler.runCurrent()
            commit.cancel()
            gate.complete(Unit)
            testScheduler.runCurrent()
            assertTrue(turn.endedInLog)
            assertEquals(1, committed.size)
        }
    }
    test("an unwritten commit is written once even when a seal lands during the write") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val writes = mutableListOf<SessionEntry>()
            val turn = RunnerTurn(id) { gate.await(); writes += it }
            val partial = SessionEntry.Notice("n", "interrupted", "stopped")
            val emitting = async { turn.events.emit(HarnessEvent.Commit(id, listOf(partial), written = false)) }
            testScheduler.runCurrent()
            turn.seal(RunEndOutcome.Cancelled)
            gate.complete(Unit)
            emitting.await()
            assertEquals(listOf<SessionEntry>(partial), writes)
        }
    }
    test("an unwritten commit of another run is the Session's, and none is written for a deleted Session") {
        val writes = mutableListOf<SessionEntry>()
        var deleted = false
        val turn = RunnerTurn(id, deleted = { deleted }) { writes += it }
        val tail = SessionEntry.Notice("tail", "test", "earlier run")
        turn.events.emit(HarnessEvent.Commit(RunId("earlier"), listOf(tail), written = false))
        assertEquals(listOf<SessionEntry>(tail), writes)
        deleted = true
        turn.events.emit(HarnessEvent.Commit(id, listOf(SessionEntry.Notice("gone", "test", "x")), written = false))
        assertEquals(1, writes.size)
    }
    test("interactions open when the turn is adopted hold its idle clock") {
        runTest {
            val turn = RunnerTurn(id) {}
            turn.seed(setOf(InteractionId("i")))
            val waiting = async { turn.awaitTerminal(10.minutes) }
            testScheduler.advanceTimeBy(60.minutes)
            assertFalse(waiting.isCompleted)
            turn.interaction(AgentEvent.InteractionResolved(InteractionId("i")))
            testScheduler.advanceTimeBy(11.minutes)
            assertFalse(waiting.await())
        }
    }
    test("a sealed run's unwritten commits are kept as the Session's") {
        val writes = mutableListOf<SessionEntry>()
        val turn = RunnerTurn(id) { writes += it }
        turn.seal(RunEndOutcome.Cancelled)
        val partial = SessionEntry.Notice("partial", "interrupted", "The harness stopped this turn (cancelled).")
        turn.events.emit(HarnessEvent.Commit(id, listOf(partial), written = false))
        assertEquals(listOf<SessionEntry>(partial), writes)
    }
    test("an open interaction holds the idle clock until it is answered") {
        runTest {
            val turn = RunnerTurn(id) {}
            val link = PendingInteraction.OpenLink(InteractionId("i"), "m", "https://example.com", "example.com")
            turn.interaction(AgentEvent.InteractionRequested(link))
            val waiting = async { turn.awaitTerminal(10.minutes) }
            testScheduler.advanceTimeBy(60.minutes)
            assertFalse(waiting.isCompleted)
            turn.interaction(AgentEvent.InteractionResolved(link.id))
            testScheduler.advanceTimeBy(9.minutes)
            assertFalse(waiting.isCompleted)
            testScheduler.advanceTimeBy(2.minutes)
            assertFalse(waiting.await())
        }
    }
    test("a turn that reports nothing for the idle time is taken as lost") {
        runTest {
            val turn = RunnerTurn(id) {}
            val waiting = async { turn.awaitTerminal(10.minutes) }
            testScheduler.advanceTimeBy(9.minutes)
            turn.events.emit(HarnessEvent.Output(id, AgentEvent.TextMessageContent("m", "x")))
            testScheduler.advanceTimeBy(9.minutes)
            assertFalse(waiting.isCompleted)
            testScheduler.advanceTimeBy(2.minutes)
            assertFalse(waiting.await())
            assertEquals(RunEndOutcome.Failed("Harness connection lost"), turn.seal(RunEndOutcome.Completed).outcome)
            val reported = RunnerTurn(id) {}
            reported.events.emit(HarnessEvent.TurnTerminal(id, RunEndOutcome.Completed))
            assertTrue(reported.awaitTerminal(10.minutes))
        }
    }
    test("a hung Remote terminal commit does not hold the seal forever, and the end it leaves uncertain is not appended again") {
        runTest {
            val gate = CompletableDeferred<Unit>()
            val port = RemotePort({ null }) { _, _ -> gate.await() }
            val turn = RunnerTurn(id, port) {}
            val commit = async { turn.store.commitRemote(listOf(RemoteCommit(id, listOf(SessionEntry.RunEnded(id.value, RunEndOutcome.Completed)))), RemoteCursor(SessionId("s"))) }
            testScheduler.runCurrent()
            val sealing = async { turn.seal(RunEndOutcome.Cancelled) }
            testScheduler.runCurrent()
            assertFalse(sealing.isCompleted)
            testScheduler.advanceTimeBy(TERMINAL_COMMIT_WAIT + 1.seconds)
            assertEquals(RunEndOutcome.Cancelled, sealing.await().outcome)
            assertFalse(turn.needsEnd)
            assertFalse(turn.endedInLog)
            gate.complete(Unit)
            commit.await()
            assertTrue(turn.endedInLog)
        }
    }
    test("a terminal commit that threw after it landed is the run's end, and one that did not land is not") {
        runTest {
            val ended = SessionEntry.RunEnded(id.value, RunEndOutcome.Completed)
            val cursor = RemoteCursor(SessionId("s"), position = 3)
            var stored: RemoteCursor? = null
            val landed = RunnerTurn(id, RemotePort({ stored }) { _, next -> stored = next; error("after the write") }) {}
            landed.store.commitRemote(listOf(RemoteCommit(id, listOf(ended))), cursor)
            assertTrue(landed.endedInLog)
            assertFalse(landed.needsEnd)
            val missed = RunnerTurn(id, RemotePort({ null }) { _, _ -> error("before the write") }) {}
            assertFailsWith<IllegalStateException> { missed.store.commitRemote(listOf(RemoteCommit(id, listOf(ended))), cursor) }
            assertFalse(missed.endedInLog)
            assertTrue(missed.needsEnd)
            val unknown = RunnerTurn(id, RemotePort({ error("unreadable") }) { _, _ -> error("unknown") }) {}
            assertFailsWith<IllegalStateException> { unknown.store.commitRemote(listOf(RemoteCommit(id, listOf(ended))), cursor) }
            assertFalse(unknown.needsEnd)
        }
    }
}
