package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import androidx.compose.runtime.mutableStateListOf
import kinuvo.app.navigation.Route
import kinuvo.app.navigation.SettingsSection
import kinuvo.ui.navigation.History
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId

private class OwnerRailHistoryTestFixture {
    fun history(compact: Boolean, vararg routes: Route) =
        History(mutableStateListOf(*routes), mutableStateListOf()).apply { this.compact = compact }
}

val OwnerRailHistoryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { OwnerRailHistoryTestFixture() } asContextForEach {
        test("task run returns to its task then home at both widths") {
            with(it) {
                for (compact in listOf(false, true)) {
                    val h = history(compact, Route.Home)
                    val task = Route.Task("review")
                    val run = Route.Chat(AgentId("echo"), SessionId("20261022-160000-review"))
                    h.open(task)
                    h.open(run)
                    assertEquals(listOf(Route.Home, task, run), h.backStack.toList())
                    h.back()
                    assertEquals(task, h.backStack.last())
                    h.back()
                    assertEquals(Route.Home, h.backStack.last())
                    assertFalse(h.canGoBack)
                    h.forward()
                    h.forward()
                    assertEquals(run, h.backStack.last())
                }
            }
        }

        test("older session from history opens its exact run and returns") {
            with(it) {
                for (compact in listOf(false, true)) {
                    val latest = Route.Chat(AgentId("echo"), SessionId("20261026-210000-journal"))
                    val older = Route.Chat(AgentId("echo"), SessionId("20261025-210000-journal"))
                    val h = history(compact, Route.Home, latest)
                    h.open(older)
                    assertEquals(older, h.backStack.last())
                    h.back()
                    assertEquals(if (compact) Route.Home else latest, h.backStack.last())
                }
            }
        }

        test("board on compact keeps the chat underneath") {
            with(it) {
                val chat = Route.Chat(AgentId("echo"), SessionId("journal"))
                val h = history(true, Route.Home, chat)
                h.open(Route.Board)
                assertEquals(listOf(Route.Home, chat, Route.Board), h.backStack.toList())
                h.back()
                assertEquals(chat, h.backStack.last())
            }
        }

        test("compact agent switch replaces the chat and keeps home") {
            with(it) {
                val h = history(true, Route.Home, Route.Chat(AgentId("echo"), SessionId("journal")))
                val other = Route.Chat(AgentId("hearth"), SessionId("boiler"))
                h.open(other)
                assertEquals(listOf(Route.Home, other), h.backStack.toList())
                h.back()
                assertEquals(Route.Home, h.backStack.last())
            }
        }

        test("settings over chat returns to the exact session at both widths") {
            with(it) {
                for (compact in listOf(false, true)) {
                    val chat = Route.Chat(AgentId("echo"), SessionId("journal"))
                    val h = history(compact, Route.Home, chat)
                    h.open(Route.Settings(AgentId("echo")), push = true)
                    h.open(Route.Settings(AgentId("echo"), SettingsSection.Connection), push = false)
                    h.back()
                    assertEquals(chat, h.backStack.last())
                }
            }
        }

        test("shell picks on compact leave nothing to go back to so the edge swipe reveals the shell") {
            with(it) {
                val chat = Route.Chat(AgentId("echo"), SessionId("journal"))
                val h = history(true, Route.Home, chat)
                for (page in listOf(Route.Board, Route.Knowledge(), Route.Computers(), Route.Settings(AgentId("echo"), SettingsSection.Routines), chat)) {
                    h.switchTo(page)
                    assertEquals(listOf(page), h.backStack.toList())
                    assertFalse(h.canGoBack)
                }
                h.open(Route.Knowledge("People/Ana"))
                assertEquals(2, h.backStack.size)
            }
        }

        test("shell picks on wide keep history") {
            with(it) {
                val chat = Route.Chat(AgentId("echo"), SessionId("journal"))
                val h = history(false, Route.Home, chat)
                h.switchTo(Route.Board)
                assertEquals(listOf(Route.Home, chat, Route.Board), h.backStack.toList())
            }
        }
    }
}
