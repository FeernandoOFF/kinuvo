package kinuvo.client

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.execution.RemoteSessionDelta
import kinuvo.protocol.runtime.ViewEvent
import kinuvo.protocol.runtime.ViewRequest
import kinuvo.protocol.session.*
import kotlin.test.*

val ViewObservationTest by testSuite {
    test("an observer receives every accepted Remote delta even when the folded state is unchanged") {
        val view = ExecutionOperations.RemoteSession
        val observed = mutableListOf<ViewChange<SessionSnapshot, RemoteSessionDelta>>()
        val watch = TransportWatch(ViewRequest("v", view.name), view, { snapshot, _ -> snapshot }, { observed += it }) {}
        val snapshot = SessionSnapshot(0, 0, emptyList())
        fun reset(epoch: String) = ViewEvent("v", epoch, 0, payload = ProtocolJson.encodeToJsonElement(view.snapshot, snapshot))
        fun delta(epoch: String, base: Long, revision: Long): ViewEvent {
            val change = RemoteSessionDelta(revision.toInt(), SessionChange.Entry((revision - 1).toInt(), SessionEntry.AssistantMessage("$revision", "$revision"), "run"))
            return ViewEvent("v", epoch, revision, base, ProtocolJson.encodeToJsonElement(view.delta, change))
        }
        assertTrue(watch.receive(reset("first")))
        assertTrue(watch.receive(delta("first", 0, 1)))
        assertTrue(watch.receive(delta("first", 1, 2)))
        assertEquals(snapshot, watch.watched.state.value)
        assertEquals(listOf(1, 2), observed.filterIsInstance<ViewChange.Delta<RemoteSessionDelta>>().map { it.value.seq })
        assertFalse(watch.receive(delta("first", 4, 5)))
        assertFalse(watch.receive(delta("other", 2, 3)))
        assertEquals(3, observed.size)
        assertTrue(watch.receive(reset("second")))
        assertTrue(watch.receive(delta("second", 0, 1)))
        assertEquals(2, observed.filterIsInstance<ViewChange.Snapshot<SessionSnapshot>>().size)
        assertEquals(1, watch.watched.resets.value)
    }
}
