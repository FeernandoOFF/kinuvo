@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.navigation.*
import kinuvo.app.connection.*
import kinuvo.app.device.*
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kinuvo.ui.navigation.*

import androidx.compose.runtime.mutableStateListOf
import kotlin.test.assertEquals
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId

private class SettingsHistoryTestFixture {
    val list = Route.Settings(AgentId("main"), SettingsSection.Routines)
    val item = list.copy(item = "heartbeat")
    val form = item.copy(editing = true)

    fun history(vararg routes: Route) = History(mutableStateListOf(*routes), mutableStateListOf())

}

val SettingsHistoryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SettingsHistoryTestFixture() } asContextForEach {
        test("moving around settings in place goes back to the chat") {
            with(it) {
                val chat = Route.Chat(AgentId("main"), SessionId("s1"))
                val h = history(chat)
                h.open(Route.Settings(AgentId("main")), push = true)
                listOf(list, item, form).forEach { h.open(it, push = false) }
                h.back()
                assertEquals(chat, h.backStack.last())
            }
        }

        test("pushed levels go back one at a time") {
            with(it) {
                val h = history(Route.Settings(AgentId("main")))
                listOf(list, item, form).forEach { h.open(it, push = true) }
                h.back()
                assertEquals(item, h.backStack.last())
            }
        }

        test("saving a pushed form returns to its item once") {
            with(it) {
                val h = history(Route.Settings(AgentId("main")), list, item, form)
                h.open(item, push = false)
                assertEquals(listOf(Route.Settings(AgentId("main")), list, item), h.backStack.toList())
            }
        }

        test("compact layouts switch sessions in place") {
            with(it) {
                val history = History(mutableStateListOf(Route.Board, Route.Chat(AgentId("main"), SessionId("s1"))), mutableStateListOf())
                history.compact = true
                history.open(Route.Chat(AgentId("main"), SessionId("s2")))
                assertEquals(Route.Board, history.backStack.first())
                assertEquals(2, history.backStack.size)
                assertEquals("s2", (history.backStack.last() as Route.Chat).sessionId?.value)
                history.compact = false
                history.open(Route.Chat(AgentId("main"), SessionId("s3")))
                assertEquals(3, history.backStack.size)
            }
        }

        test("shared agent selection keeps compact history and back coherent", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    val store = ViewModelStore()
                    val prefs = object : Preferences {
                        private val values = mutableMapOf<String, String>()
                        override fun get(key: String) = values[key]
                        override fun set(key: String, value: String?) {
                            if (value == null) values.remove(key) else values[key] = value
                        }
                        override fun clear() = values.clear()
                    }
                    val credentials = object : DeviceCredentials {
                        override fun read(server: String): String? = null
                        override fun write(server: String, token: String) {}
                        override fun delete(server: String) {}
                    }
                    val reader = object : DeviceReader {
                        override val kinds = emptyList<String>()
                        override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                        override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                    }
                    val access = DeviceAccess(prefs, reader)
                    val owner = ConnectedServer(Notifications(emptyList()), access)
                    val app = AppViewModel(Servers(prefs, credentials = credentials), Device("test"), owner, access)
                    store.put("app", app)
                    try {
                        val a = Route.Chat(AgentId("A"), compose = true)
                        val h = history(Route.Board, a).apply { compact = true }
                        app.showView(a)
                        val select: (String) -> Unit = { id ->
                            app.selectAgent(AgentId(id), h.backStack.last(), h.compact) { h.open(it); app.showView(it) }
                        }
                        select("B")
                        assertEquals("B", (h.backStack.last() as Route.Chat).agentId?.value)
                        assertEquals("B", app.state.value.agentId?.value)
                        assertEquals(2, h.backStack.size)
                        select("A")
                        assertEquals(a, h.backStack.last())
                        h.back()
                        app.showView(h.backStack.last())
                        assertEquals(Route.Board, h.backStack.last())
                        h.forward()
                        app.showView(h.backStack.last())
                        assertEquals(a, h.backStack.last())
                        assertEquals("A", app.state.value.agentId?.value)
                    } finally { store.clear(); Dispatchers.resetMain() }
                }
            }
        }
    }
}
