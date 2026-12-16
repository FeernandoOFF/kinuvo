package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.ChangePreview
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.session.*
import kinuvo.protocol.tool.ToolNames
import kinuvo.testing.testClock
import kotlin.test.*

val SessionUpdatesTest by testSuite {
    for (bytes in listOf(1, Int.MAX_VALUE)) test("interrupt previews are redacted in snapshot and continuation run pages at $bytes bytes") {
        val fixture = RuntimeFixture()
        val agent = fixture.agent.id
        val log = SessionLog(fixture.store, snapshotEntryBytes = bytes, clock = testClock)
        val session = log.createSession(agent, "").id
        val interaction = PendingInteraction.Approval(InteractionId("approval"), ToolCallId("call"), ToolNames.AGENTS_WAIT, "{}",
            preview = ChangePreview("Child result", body = "sensitive child content"))
        log.publish(agent, session, AgentEvent.RunStarted(RunId("run")))
        log.publish(agent, session, AgentEvent.InteractionRequested(interaction))
        val original = log.capture(agent, session)
        val redacted = original.map { SessionUpdate(agent, session, it).forCaller(false).change }
        val snapshot = assertIs<SessionChange.Snapshot>(redacted.first()).snapshot
        assertNull(assertIs<PendingInteraction.Approval>(snapshot.state.pending.single()).preview!!.body)
        val runs = snapshot.run + redacted.filterIsInstance<SessionChange.Continued>().flatMap { it.run }
        val interrupted = runs.map { it.event }.filterIsInstance<AgUiEvent.RunFinished>().single()
        assertIs<RunOutcome.Interrupted>(interrupted.outcome)
        assertTrue(runs.isNotEmpty())
        if (bytes == 1) assertTrue(redacted.filterIsInstance<SessionChange.Continued>().any { it.run.isNotEmpty() })
        else assertTrue(snapshot.run.isNotEmpty())
        for (change in redacted) assertFalse(ProtocolJson.encodeToString(SessionChange.serializer(), change).contains("sensitive child content"))
        for (change in original) assertEquals(change, SessionUpdate(agent, session, change).forCaller(true).change)
        assertTrue(original.any { ProtocolJson.encodeToString(SessionChange.serializer(), it).contains("sensitive child content") })
        val replay = redacted.map { ProtocolJson.decodeFromString(SessionChange.serializer(), ProtocolJson.encodeToString(SessionChange.serializer(), it)) }
        assertEquals(redacted, replay)
        assertTrue(original.any { it != SessionUpdate(agent, session, it).forCaller(false).change })
    }
}
