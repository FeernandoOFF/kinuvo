package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.yield
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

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
    test("revocation waits for an in-flight write and rejects subsequent writes") {
        coroutineScope {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val turn = RunnerTurn(id) { entered.complete(Unit); release.await() }
            val write = async { turn.store.append(id, emptyList()) }
            entered.await()
            val sealed = async { turn.seal(RunEndOutcome.Completed) }
            yield()
            assertFalse(sealed.isCompleted)
            release.complete(Unit)
            write.await(); sealed.await()
            assertFailsWith<IllegalStateException> { turn.store.append(id, emptyList()) }
        }
    }
}
