package kinuvo.protocol.reflection

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.ProtocolJson
import kotlin.test.assertEquals

val ReflectionMemoryChangeTest by testSuite {
    test("reflection without changes has no memory diffs") {
        val result = ProtocolJson.decodeFromString(ReflectionResult.serializer(), """{"memory":1,"userNotes":2}""")
        assertEquals(emptyList(), result.memoryChanges)
        assertEquals(3, result.total)
    }
}
