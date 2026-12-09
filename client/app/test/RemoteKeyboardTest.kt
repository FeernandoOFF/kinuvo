package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.screen.*
import kinuvo.protocol.screen.*
import kotlin.test.*

val RemoteKeyboardTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("composition is committed once and paste preserves unicode") {
        assertTrue(remoteTextEdit(RemoteInputAnchor + "に", true).actions.isEmpty())
        assertTrue(remoteTextEdit(RemoteInputAnchor + "日本", true).actions.isEmpty())
        val committed = remoteTextEdit(RemoteInputAnchor + "日本語 👋\npasted", false)
        assertEquals(listOf(ScreenAction(ScreenActionKind.Type, text = "日本語 👋\npasted")), committed.actions)
        assertEquals(RemoteInputAnchor, committed.text)
        assertTrue(remoteTextEdit(RemoteInputAnchor, false).actions.isEmpty())
    }

    test("mobile deletion and composition cancellation do not duplicate input") {
        assertEquals(listOf(ScreenAction(ScreenActionKind.Key, key = "Backspace")), remoteTextEdit("", false).actions)
        assertTrue(remoteTextEdit(RemoteInputAnchor, false).actions.isEmpty())
        assertEquals(listOf(ScreenAction(ScreenActionKind.Type, text = "a")), remoteTextEdit(RemoteInputAnchor + "a", false).actions)
    }
}
