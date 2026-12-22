@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.ui.session.ConnectionStrip
import androidx.compose.foundation.layout.Column
import kinuvo.ui.navigation.*
import com.composables.ui.theme.LocalInteractionMode
import com.composables.ui.theme.InteractionMode
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.browser.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.screen.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.agent.AgentSettings
import kinuvo.app.session.SessionList
import kinuvo.app.connection.Server
import kinuvo.app.navigation.Route
import kinuvo.app.navigation.home
import kinuvo.app.home.Today
import kinuvo.ui.home.HomeActions
import kinuvo.ui.home.HomeContent
import kinuvo.ui.home.HomeUi
import kinuvo.ui.navigation.History
import kinuvo.ui.navigation.Shell
import kinuvo.ui.navigation.ShellState
import kinuvo.ui.navigation.ShellActions
import kinuvo.ui.navigation.ShellChrome
import kinuvo.ui.session.ServerMenuState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Lucide
import com.composables.ui.components.Text
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kinuvo.app.screen.LiveViewModel
import kinuvo.app.screen.ScreensRepository
import kinuvo.ui.panel.*
import kinuvo.app.panel.*
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import kinuvo.app.session.ChatRow
import kinuvo.ui.session.StepsView
import kinuvo.app.session.ChatItem
import kinuvo.client.ConnectionState
import kinuvo.protocol.session.SessionInfo
import kinuvo.ui.design.KinuvoTheme
import kinuvo.ui.design.LocalPopovers
import kinuvo.ui.design.Popovers
import kinuvo.ui.session.ChatActions
import kinuvo.ui.session.ChatContent
import kinuvo.app.session.ChatState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.*

private class ChatChromeTestFixture {
    fun ImageComposeScene.nodes(): List<SemanticsNode> {
        fun flatten(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::flatten)
        return semanticsOwners.flatMap { flatten(it.unmergedRootSemanticsNode) }
    }

    fun ImageComposeScene.node(label: String) = nodes().firstOrNull {
        it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true ||
            it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
    }

    fun ImageComposeScene.click(label: String) {
        var target = requireNotNull(node(label)) { "Missing $label" }
        while (target.config.getOrNull(SemanticsActions.OnClick) == null) target = requireNotNull(target.parent)
        target.config[SemanticsActions.OnClick].action!!.invoke()
    }

    fun ImageComposeScene.screenshot(name: String, time: Long) {
        File("build/screens").apply { mkdirs() }.resolve("$name.png")
            .writeBytes(render(time).encodeToData(EncodedImageFormat.PNG)!!.bytes)
    }
}

val ChatChromeTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ChatChromeTestFixture() } asContextForEach {
        test("output tool attachments offer preview and download") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val attachment = Attachment("file", "output.png", "image/png", 8)
                    var loaded: String? = null
                    var previewed: String? = null
                    var downloaded: String? = null
                    ImageComposeScene(600, 600, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = true) {
                            StepsView(ChatRow.Steps(listOf(ChatItem.ToolCall("tool", ToolCallId("t"), "Image output", "", result = "", attachments = listOf(attachment)))),
                                active = false, actions = ChatActions(onLoadAttachment = { loaded = it }, onPreviewAttachment = { previewed = it }, onSaveAttachment = { downloaded = it }))
                        }
                    }).use { scene ->
                        var time = 0L
                        fun frame() { repeat(5) { scene.render(time.also { time += 200_000_000 }) } }
                        frame(); scene.click("Image output"); frame()
                        assertEquals("file", loaded)
                        assertNotNull(scene.node("output.png"))
                        scene.click("output.png"); frame()
                        assertEquals("file", previewed)
                        scene.click("Save output.png"); frame()
                        assertEquals("file", downloaded)
                    }
                }
            }
        }

        test("phone today never offers back and its menu and pill open the drawer") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    var drawerOpened = false
                    ImageComposeScene(390, 844, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = true) {
                            CompositionLocalProvider(LocalInteractionMode provides InteractionMode.Touch, LocalHomeChrome provides HomeChrome({ drawerOpened = true }, wide = false)) {
                                HomeContent(HomeUi(Today(kotlinx.datetime.LocalDate(2026, 10, 27))), HomeActions(), wide = false)
                            }
                        }
                    }).use { scene ->
                        var time = 0L
                        fun frame() { repeat(5) { scene.render(time.also { time += 200_000_000 }) } }
                        frame()
                        assertNull(scene.node("Back"))
                        scene.click("Today")
                        assertTrue(drawerOpened)
                        drawerOpened = false
                        scene.click("Home and agents")
                        assertTrue(drawerOpened)
                    }
                }
            }
        }

        test("phone task session back returns to its task and pill still opens agent settings") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val task = Route.Task("review")
                    val history = History(mutableStateListOf(Route.Home, task, Route.Chat(AgentId("echo"), SessionId("review-run"))), mutableStateListOf()).apply { compact = true }
                    var settingsOpened = false
                    ImageComposeScene(390, 844, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = true) {
                            CompositionLocalProvider(LocalInteractionMode provides InteractionMode.Touch) {
                                ChatContent(ChatState(agent = AgentInfo(AgentId("echo"), "Echo", "host"), loaded = true),
                                    ConnectionState.Connected("Test"), null, ChatActions(onSettings = { settingsOpened = true }), wide = false, onToggleShell = {},
                                    onBack = history::back.takeIf { history.backStack.getOrNull(history.backStack.lastIndex - 1)?.home == true })
                            }
                        }
                    }).use { scene ->
                        repeat(5) { scene.render(it * 200_000_000L) }
                        assertNotNull(scene.node("Back"))
                        assertNull(scene.node("Agents and sessions"))
                        scene.click("Echo settings")
                        assertTrue(settingsOpened)
                        scene.click("Back")
                        assertEquals(task, history.backStack.last())
                    }
                }
            }
        }

        test("desktop rename opens and saves") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    var renamed: String? = null
                    val info = SessionInfo(SessionId("s1"), AgentId("main"), "Original title")
                    ImageComposeScene(1100, 850, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = false) {
                            val popovers = remember { Popovers() }
                            CompositionLocalProvider(LocalPopovers provides popovers) {
                                Box(Modifier.fillMaxSize()) {
                                    ChatContent(ChatState(selected = info.id, sessions = listOf(info), loaded = true, items = listOf(ChatItem.User("u", "Hello"))),
                                        ConnectionState.Connected("Test"), null, ChatActions(onRename = { renamed = it }))
                                    popovers.Host()
                                }
                            }
                        }
                    }).use { scene ->
                        var time = 0L
                        fun frame() { repeat(5) { scene.render(time.also { time += 200_000_000 }) } }
                        frame()
                        scene.click("More"); frame()
                        scene.click("Rename"); frame()
                        assertNotNull(scene.node("Rename Session"))
                        scene.screenshot("desktop-rename", time)
                        val input = scene.nodes().first { it.config.getOrNull(SemanticsProperties.EditableText)?.text == info.title }
                        input.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Trip plans"))
                        frame()
                        scene.click("Save"); frame()
                        assertEquals("Trip plans", renamed)
                        assertNull(scene.node("Rename Session"))
                    }
                }
            }
        }

        test("connection strip shows reconnecting offline then clears after recovery") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    runTest {
                        val connection = mutableStateOf<ConnectionState>(ConnectionState.Connected("Test"))
                        ImageComposeScene(390, 844, Density(1f), coroutineContext = StandardTestDispatcher(testScheduler), content = {
                            KinuvoTheme(dark = false) {
                                val strips = remember { kinuvo.ui.design.Strips() }
                                CompositionLocalProvider(kinuvo.ui.design.LocalStrips provides strips) {
                                    Column(Modifier.fillMaxSize()) {
                                        kinuvo.ui.design.StripHost(strips)
                                        Box(Modifier.weight(1f)) { ChatContent(ChatState(loaded = true, items = listOf(ChatItem.User("u1", "Hello"))), connection.value, null, ChatActions()) }
                                    }
                                    ConnectionStrip(connection.value, null)
                                }
                            }
                        }).use { scene ->
                            // Applies writes made outside a snapshot, the test's and the strip's effects', before each render.
                            fun frame() { repeat(5) { Snapshot.sendApplyNotifications(); testScheduler.runCurrent(); scene.render(testScheduler.currentTime * 1_000_000); testScheduler.advanceTimeBy(100) } }
                            // Up to 2.5 s more, inside the next threshold: CI sometimes needs extra frames, cause unknown.
                            fun shown(text: String) = (0..5).firstNotNullOfOrNull { if (it > 0) frame(); scene.node(text) }
                            frame()
                            connection.value = ConnectionState.Disconnected("Connection lost")
                            frame()
                            assertNull(scene.node("Reconnecting…"))
                            testScheduler.advanceTimeBy(3_000); frame()
                            assertNotNull(shown("Reconnecting…"))
                            testScheduler.advanceTimeBy(5_000); frame()
                            assertNotNull(shown("Offline · Connection lost. Retrying…"))
                            // Above the screen, not by the input.
                            assertTrue(scene.node("Offline · Connection lost. Retrying…")!!.boundsInRoot.bottom < scene.node("Hello")!!.boundsInRoot.top)
                            scene.screenshot("chat-offline-snackbar", testScheduler.currentTime * 1_000_000)
                            connection.value = ConnectionState.Connected("Test")
                            frame()
                            assertNotNull(shown("Connected"))
                            testScheduler.advanceTimeBy(2_000); repeat(4) { frame() }
                            assertNull(scene.node("Connected"))
                        }
                    }
                }
            }
        }

        test("a version mismatch shows right away") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    runTest {
                        val reason = "This Server is too old for this app. Update the Server."
                        ImageComposeScene(390, 844, Density(1f), coroutineContext = StandardTestDispatcher(testScheduler), content = {
                            KinuvoTheme(dark = false) {
                                val strips = remember { kinuvo.ui.design.Strips() }
                                CompositionLocalProvider(kinuvo.ui.design.LocalStrips provides strips) {
                                    Column(Modifier.fillMaxSize()) {
                                        kinuvo.ui.design.StripHost(strips)
                                        ChatContent(ChatState(loaded = true, items = listOf(ChatItem.User("u1", "Hello"))),
                                            ConnectionState.Disconnected(reason, incompatible = true), null, ChatActions())
                                    }
                                    ConnectionStrip(ConnectionState.Disconnected(reason, incompatible = true), null)
                                }
                            }
                        }).use { scene ->
                            repeat(5) { testScheduler.runCurrent(); scene.render(testScheduler.currentTime * 1_000_000); testScheduler.advanceTimeBy(100) }
                            assertNotNull(scene.node("$reason Retrying…"))
                            scene.screenshot("chat-incompatible-snackbar", testScheduler.currentTime * 1_000_000)
                        }
                    }
                }
            }
        }

        test("phone offers agent navigation and session approval controls") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val agent = AgentInfo(AgentId("echo"), "Echo", "host")
                    val session = SessionInfo(SessionId("journal"), agent.id, "Evening journal")
                    ImageComposeScene(390, 844, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = true) {
                            CompositionLocalProvider(LocalInteractionMode provides InteractionMode.Touch) {
                                ChatContent(ChatState(agent = agent, selected = session.id, sessions = listOf(session), loaded = true,
                                    defaults = AgentSettings("model", "medium", "default", "host")),
                                    ConnectionState.Connected("Test"), null, ChatActions(), wide = false, onToggleShell = {})
                            }
                        }
                    }).use { scene ->
                        repeat(5) { scene.render(it * 200_000_000L) }
                        assertNotNull(scene.node("Agents and sessions"))
                        assertNull(scene.node("Back"))
                        assertNotNull(scene.node("Echo settings"))
                        assertNotNull(scene.node("Ask before acting in this Session: default"))
                        assertNull(scene.node("Session settings"))
                    }
                }
            }
        }

        test("empty chat shows browser without session menu") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val agent = AgentInfo(AgentId("echo"), "Echo", "host")
                    for (touch in listOf(true, false)) {
                        ImageComposeScene(390, 844, Density(1f), coroutineContext = Dispatchers.Main, content = {
                            KinuvoTheme(dark = true) {
                                CompositionLocalProvider(LocalInteractionMode provides if (touch) InteractionMode.Touch else InteractionMode.Pointer) {
                                    ChatContent(ChatState(agent = agent, loaded = true), ConnectionState.Connected("Test"), null,
                                        ChatActions(onBrowser = {}), wide = !touch)
                                }
                            }
                        }).use { scene ->
                            repeat(5) { scene.render(it * 200_000_000L) }
                            assertNotNull(scene.node("Browser"))
                            assertNull(scene.node("More"))
                            assertNull(scene.node("Statistics"))
                        }
                    }
                }
            }
        }





        test("narrow desktop header leaves room for the session title") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val agent = AgentInfo(AgentId("echo"), "Echo", "host")
                    val session = SessionInfo(SessionId("journal"), agent.id, "Evening journal", routine = kinuvo.protocol.routine.RoutineRef("journal", "Evening journal"))
                    ImageComposeScene(286, 900, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = true) {
                            CompositionLocalProvider(LocalInteractionMode provides InteractionMode.Pointer) {
                                ChatContent(ChatState(agent = agent, selected = session.id, sessions = listOf(session), loaded = true, items = listOf(ChatItem.User("u", "Hello"))),
                                    ConnectionState.Connected("Test"), null, ChatActions(), wide = true, onToggleShell = {})
                            }
                        }
                    }).use { scene ->
                        repeat(5) { scene.render(it * 200_000_000L) }
                        assertTrue(scene.node("Evening journal")!!.boundsInRoot.width >= 80f)
                        assertNotNull(scene.node("Echo's settings"))
                        assertNotNull(scene.node("Routine run"))
                        assertNull(scene.node("Statistics"), "Statistics live in the More menu")
                        assertNotNull(scene.node("More"))
                    }
                }
            }
        }

        test("external requests and notices render without native settings") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val agent = AgentInfo(AgentId("a"), "External", "external", executionKind = ExecutionKind.Acp)
                    val prompt = PendingInteraction.Questions(InteractionId("q"), ToolCallId("t"), "Travel details", listOf(Question("seat", "Seat", QuestionKind.Text)))
                    val caps = SessionCapabilities(server = ServerCapabilities("s"), execution = ExecutionCapabilities(policyTolerances = setOf("default")))
                    ImageComposeScene(1000, 1400, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = true) {
                            ChatContent(ChatState(agent = agent, selected = SessionId("s"), loaded = true, capabilities = caps,
                                defaults = AgentSettings("model", "medium", "default", "provider"),
                                items = listOf(ChatItem.Notice("n", "history_gap", "Earlier history is unavailable")),
                                pending = listOf(prompt, PendingInteraction.Unsupported(InteractionId("other"), "Another request"))),
                                ConnectionState.Connected("Test"), null, ChatActions(), wide = true)
                        }
                    }).use { scene ->
                        repeat(5) { scene.render(it * 200_000_000L) }
                        assertNotNull(scene.node("Travel details"))
                        assertNotNull(scene.node("Another request"))
                        assertNotNull(scene.node("Earlier history is unavailable"))
                        assertNotNull(scene.node("Ask before acting in this Session: default"))
                        assertNull(scene.node("Waiting"))
                        assertTrue(scene.node("Travel details")!!.boundsInRoot.bottom < scene.node("Message")!!.boundsInRoot.top)
                        File("build/screens").mkdirs()
                        File("build/screens/composer-connected-notices.png").writeBytes(scene.render().encodeToData(EncodedImageFormat.PNG)!!.bytes)
                    }
                }
            }
        }

        for ((reason, explanation) in listOf("session_lost" to "Connection ended", "archived" to "Saved history only")) {
            test("$reason shows history without a resume card") {
                javax.swing.SwingUtilities.invokeAndWait {
                    val caps = SessionCapabilities(server = ServerCapabilities("s"), chat = CapabilityState.unavailable(explanation, reason), execution = ExecutionCapabilities(resume = true))
                    ImageComposeScene(1000, 1000, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = true) {
                            ChatContent(ChatState(agent = AgentInfo(AgentId("a"), "Wren", "external", executionKind = ExecutionKind.Acp), selected = SessionId("s"), loaded = true,
                                capabilities = caps, phase = ExecutionPhase.Lost, resume = true, items = listOf(ChatItem.Assistant("m", "Saved reply"))),
                                ConnectionState.Connected("Test"), null, ChatActions(), wide = true)
                        }
                    }).use { scene ->
                        repeat(5) { scene.render(it * 200_000_000L) }
                        assertNotNull(scene.node("Saved reply"))
                        assertNull(scene.node("Resume session"))
                        if (reason == "session_lost") {
                            assertNotNull(scene.node("Message"))
                            assertNull(scene.node("Session ended"))
                            assertNull(scene.node("Resume this Session to keep chatting."))
                            assertNull(scene.node("Also shown on your other Devices with access. The first answer wins."))
                        }
                    }
                }
            }
        }

        test("phone chat information is attached to composer") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val caps = SessionCapabilities(server = ServerCapabilities("s"), chat = CapabilityState.unavailable("Codex Work is offline", "host_offline"))
                    ImageComposeScene(390, 760, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = true) {
                            ChatContent(ChatState(agent = AgentInfo(AgentId("a"), "Wren", "external", executionKind = ExecutionKind.Acp), selected = SessionId("s"), loaded = true,
                                capabilities = caps), ConnectionState.Connected("Test"), null, ChatActions(), wide = false)
                        }
                    }).use { scene ->
                        repeat(5) { scene.render(it * 200_000_000L) }
                        val explanation = assertNotNull(scene.node("Codex Work is offline"))
                        val action = assertNotNull(scene.node("Check again"))
                        assertTrue(explanation.boundsInRoot.bottom <= action.boundsInRoot.top)
                        assertTrue(action.boundsInRoot.bottom < scene.node("Message")!!.boundsInRoot.top)
                        File("build/screens").mkdirs()
                        File("build/screens/composer-connected-phone.png").writeBytes(scene.render().encodeToData(EncodedImageFormat.PNG)!!.bytes)
                    }
                }
            }
        }



        test("typing during a run queues or steers and queued messages can be cancelled") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val queued = mutableListOf<String>()
                    val steered = mutableListOf<String>()
                    val cancelled = mutableListOf<String>()
                    val unsent = mutableStateOf<String?>("Also check the tests")
                    ImageComposeScene(900, 760, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        CompositionLocalProvider(LocalInteractionMode provides InteractionMode.Pointer) {
                            KinuvoTheme(dark = false) {
                                ChatContent(ChatState(loaded = true, running = true, canQueue = true, canSteer = true, unsent = unsent.value,
                                    queued = listOf(kinuvo.protocol.session.QueuedMessage("q1", "Then deploy to staging")),
                                    items = listOf(ChatItem.User("u", "Refactor the exec backend"))),
                                    ConnectionState.Connected("Test"), null,
                                    ChatActions(onQueue = { queued += it }, onSteer = { steered += it }, onCancelQueued = { cancelled += it }), wide = true)
                            }
                        }
                    }).use { scene ->
                        repeat(5) { scene.render(it * 200_000_000L) }
                        assertNotNull(scene.node("Stop"), "Stop stays while typing during a run")
                        assertNotNull(scene.node("Queued · sends after this turn"))
                        scene.screenshot("chat-queue-steer", 1_000_000_000L)
                        scene.click("Queue")
                        assertEquals(listOf("Also check the tests"), queued)
                        unsent.value = "Use the new API instead"
                        repeat(3) { scene.render((6 + it) * 200_000_000L) }
                        scene.click("More ways to send")
                        repeat(3) { scene.render((9 + it) * 200_000_000L) }
                        scene.click("Steer now")
                        assertEquals(listOf("Use the new API instead"), steered)
                        scene.click("Cancel")
                        assertEquals(listOf("q1"), cancelled)
                    }
                }
            }
        }

        test("a finished reply can be read aloud and stopped") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    var read: Pair<String, String>? = null
                    var stopped = false
                    val reading = mutableStateOf<String?>(null)
                    ImageComposeScene(900, 700, Density(1f), coroutineContext = Dispatchers.Main, content = {
                        KinuvoTheme(dark = false) {
                            ChatContent(ChatState(loaded = true, readingAloud = reading.value, items = listOf(ChatItem.User("u", "Hi"), ChatItem.Assistant("m", "**Hello** there"))),
                                ConnectionState.Connected("Test"), null, ChatActions(onReadAloud = { id, text -> read = id to text }, onStopReading = { stopped = true }), wide = true)
                        }
                    }).use { scene ->
                        repeat(5) { scene.render(it * 200_000_000L) }
                        scene.click("Read aloud")
                        assertEquals("m" to "**Hello** there", read)
                        reading.value = "m"
                        repeat(3) { scene.render((5 + it) * 200_000_000L) }
                        scene.click("Stop reading")
                        assertTrue(stopped)
                    }
                }
            }
        }
    }
}
