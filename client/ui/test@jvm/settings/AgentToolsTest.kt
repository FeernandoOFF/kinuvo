package kinuvo.ui.settings

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.tool.ToolNames
import kotlin.test.assertEquals

val AgentToolsTest by testSuite {
    test("every optional tool group has a switch") {
        assertEquals(ToolNames.OPTIONAL.toSet() - ToolNames.AGENT_MANAGE, TOOLS.map { it.first }.toSet())
    }
}
