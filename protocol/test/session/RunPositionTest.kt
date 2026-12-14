package kinuvo.protocol.session

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agui.AgUiEvent
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val RunPositionTest by testSuite {
    test("a cursor fences duplicate stale foreign and gapped events") {
        val start = SessionChange.Run(AgUiEvent.RunStarted("s", "r"), "r", 0)
        val content = SessionChange.Run(AgUiEvent.TextMessageContent("m", "x"), "r", 1)
        val initial = RunPosition("r")
        assertFalse(initial.accepts(content))
        val opened = initial.advance(start)
        assertTrue(opened.accepts(content))
        assertEquals(opened, opened.advance(start))
        assertEquals(opened, opened.advance(content.copy(runId = "foreign")))
        assertEquals(opened, opened.advance(content.copy(index = 2)))
        val accepted = opened.advance(content)
        assertEquals(1, accepted.index)
        assertEquals(accepted, accepted.advance(content))
        assertEquals(accepted, accepted.advance(start))
        assertFalse(initial.accepts(start.copy(event = AgUiEvent.RunStarted("s", "foreign"))))
        assertEquals(content, ProtocolJson.decodeFromString(SessionChange.Run.serializer(), ProtocolJson.encodeToString(SessionChange.Run.serializer(), content)))
    }
}
