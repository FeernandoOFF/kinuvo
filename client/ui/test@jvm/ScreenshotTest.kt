package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.ConnectState
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Workflow

import kinuvo.client.ManagementAccessMessage
import kinuvo.app.connection.*
import kinuvo.app.session.*
import kinuvo.app.agent.*
import kinuvo.app.settings.*
import kinuvo.app.settings.McpCatalog
import kinuvo.ui.agent.*
import kinuvo.ui.settings.*
import kinuvo.app.board.*
import kinuvo.app.knowledge.*
import kinuvo.app.navigation.*
import kinuvo.app.artifacts.*
import kinuvo.ui.connection.*
import kinuvo.ui.session.*
import kinuvo.ui.board.*
import kinuvo.ui.knowledge.*
import kinuvo.ui.artifacts.*
import kinuvo.ui.routine.*
import kinuvo.ui.navigation.*

import kinuvo.app.home.*
import kinuvo.ui.home.*
import kinuvo.ui.design.Reveal
import kinuvo.ui.design.BottomSheet

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import com.composables.ui.components.VerticalSeparator
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.ui.theme.LocalInteractionMode
import com.composables.ui.theme.InteractionMode
import com.composables.ui.theme.backgroundColor
import com.composables.ui.components.Text
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import kotlinx.coroutines.Dispatchers
import kinuvo.client.ConnectionState
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.capability.CapabilityState
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.capability.SessionCapabilities
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.usage.Usage
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.routine.ActiveHours
import kinuvo.protocol.routine.Routine
import kinuvo.protocol.routine.RunStatus
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.artifact.*
import kinuvo.protocol.board.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.mcp.*
import kinuvo.protocol.model.*
import kinuvo.protocol.plugin.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.screen.*
import kinuvo.protocol.secret.*
import kinuvo.protocol.service.*
import kinuvo.protocol.session.*
import kinuvo.protocol.settings.*
import kinuvo.protocol.skill.*
import kinuvo.protocol.usage.*
import kinuvo.ui.design.KinuvoTheme
import kinuvo.ui.voice.AgentOrb
import kinuvo.ui.voice.CallStrip
import kinuvo.ui.design.Strips
import kinuvo.ui.design.Strip
import kinuvo.ui.design.StripHost
import kinuvo.ui.design.StripFrame
import kinuvo.ui.design.LocalStrips
import kinuvo.ui.voice.CallApprovalSheet
import kinuvo.ui.voice.CallExternalApprovalSheet
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.execution.ExternalApprovalOption
import kinuvo.ui.voice.LiveCallScreen
import kinuvo.ui.voice.OrbMood
import kinuvo.ui.onboarding.AvatarInk
import androidx.compose.foundation.text.input.rememberTextFieldState
import kinuvo.ui.design.Composer
import kinuvo.ui.design.Markdown
import kinuvo.ui.design.color
import org.jetbrains.skia.EncodedImageFormat
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.io.ByteArrayOutputStream
import java.awt.image.BufferedImage
import java.awt.Color as AwtColor
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64

/** Renders the main screens to `build/screens/` for eyeballing UI changes: `./gradlew :client:ui:jvmTest`. */
private class ScreenshotTestFixture {
    val out = File("build/screens").apply { mkdirs() }

    val agent = AgentInfo(AgentId("main"), "Kinuvo", "host")
    val agents = listOf(agent, AgentInfo(AgentId("research"), "Researcher", "container"), AgentInfo(AgentId("home"), "Hearth", "host"))
    val today = java.time.LocalDate.now().format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
    val earlier = java.time.LocalDate.now().minusDays(3).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
    val sessions = listOf(
        SessionInfo(SessionId("$today-101500-a1"), AgentId("main"), "Refactor the exec backend"),
        SessionInfo(SessionId("$today-090000-a2"), AgentId("main"), "What skills do you have access to?", SessionStatus.Running),
        SessionInfo(SessionId("$today-080000-a5"), AgentId("main"), "Morning brief", routine = RoutineRef("r1", "Morning brief"), answered = true),
        SessionInfo(SessionId("$earlier-170000-a3"), AgentId("main"), "Weekly review feature", favorite = true),
        SessionInfo(SessionId("$earlier-120000-a4"), AgentId("main"), "Clean up the build", SessionStatus.Waiting),
        SessionInfo(SessionId("20250101-120000-a6"), AgentId("main"), "Plan the Lisbon trip", task = "t1"),
        SessionInfo(SessionId("20250101-090000-a7"), AgentId("main"), "Inbox triage"),
        SessionInfo(SessionId("20241201-090000-a8"), AgentId("main"), "Old chat"),
    )
    val state = ChatState(
        agent = agent,
        sessions = sessions,
        selected = sessions.first().id,
        running = true,
        items = listOf(
            ChatItem.User("u1", "Can you check what's **uncommitted** in the repo and summarise it?"),
            ChatItem.Reasoning("r1", "The user wants a summary of git status. I'll run git status first."),
            ChatItem.ToolCall("t1", ToolCallId("t1"), "shell", """{"command":"git status --short"}""", result = " M core/src/Harness.kt\n?? ui/src/design/", identity = ToolIdentity(PluginInstanceId("kinuvo.exec"), "shell")),
            ChatItem.ToolCall("t2", ToolCallId("t2"), "github__list_pull_requests", """{"repo":"harness"}""", result = "[]", identity = ToolIdentity(PluginInstanceId("kinuvo.mcp", "shared/github"), "list_pull_requests")),
            ChatItem.Assistant(
                "a1",
                """
                Here's what's uncommitted:

                1. `core/src/Harness.kt` — **modified**, wiring for the new exec backend
                2. `ui/src/design/` — a new *design system* package

                | File | Status |
                |------|--------|
                | Harness.kt | modified |
                | design/ | new |

                ```kotlin
                fun main() = println("hello")
                ```

                See [the docs](https://example.com) for more.
                """.trimIndent(),
            ),
            ChatItem.ToolCall(
                "t3", ToolCallId("t3"), "shell", """{"command":"git commit -am wip"}""", identity = ToolIdentity(PluginInstanceId("kinuvo.exec"), "shell"),
                approval = PendingInteraction.Approval(InteractionId("a1"), ToolCallId("t3"), "shell", """{"command":"git commit -am wip"}""", "git commit", Risk.Medium, "git can change things"),
            ),
            ChatItem.Error("e1", "Tool failed: permission denied"),
        ),
    )
    val usage = Usage("codex", listOf(Usage.Window("primary", 42.0, 300), Usage.Window("secondary", 91.0, 10080)))
    val pairing = PairingInfo("123456", kotlin.time.Clock.System.now() + kotlin.time.Duration.parse("10m"), listOf("http://192.168.1.12:8787", "http://100.82.82.99:8787"))
    val servers = ServerMenuState(
        servers = listOf(Server.Embedded, Server.Remote("ws://home:8787/ws", "token")),
        active = Server.Embedded,
    )

    val now = 1_790_000_000_000L
    val routines = listOf(
        Routine("heartbeat", AgentId("main"), "Heartbeat", "- Anything due in my calendar?\n- Unread mail from family", Trigger.Every(30), "Europe/Dublin",
            activeHours = ActiveHours("08:00", "22:00"), heartbeat = true, nextRunAt = now + 12 * 60_000, lastRunAt = now - 18 * 60_000, lastStatus = RunStatus.Silent),
        Routine("r1", AgentId("main"), "Morning brief", "Summarize my unread email and today's calendar. Keep it under 10 bullets.", Trigger.Cron("0 9 * * MON-FRI"), "Europe/Dublin",
            nextRunAt = now + 14 * 3_600_000, lastRunAt = now - 10 * 3_600_000, lastStatus = RunStatus.Ok, lastSessionId = SessionId("20260920-090000-ab12")),
        Routine("r2", AgentId("main"), "Release watcher", "Check GitHub for new Kotlin releases.", Trigger.Every(360), "Europe/Dublin",
            lastRunAt = now - 3_600_000, lastStatus = RunStatus.Error, lastError = "web_fetch: connection timed out", nextRunAt = now + 5 * 3_600_000),
        Routine("r3", AgentId("main"), "Call the dentist", "Remind me to call the dentist.", Trigger.Once(now - 3_600_000), "Europe/Dublin", enabled = false, lastRunAt = now - 3_600_000, lastStatus = RunStatus.Ok),
    )
    val config = AgentConfig(
        details = AgentDetails(
            agents.first(), AgentSettings("gpt-5.6-sol", "medium", "default", "host", listOf("~/projects"), listOf("memory", "web_fetch", "skills", "schedule")),
            "# Kinuvo\n\nA personal assistant. Curious, warm, direct.\n", "- Be concise; skip filler and flattery.\n- Say when you are unsure.\n",
            TrustRules(shell = listOf("git commit", "./gradlew test"), deny = DenyRules(shell = listOf("git push --force*"))),
        ),
        skills = listOf(
            SkillInfo("weekly-review", "Run the Friday review of open loops and next week's calendar."),
            SkillInfo("pdf", "Read, fill and merge PDF files.", scope = ConfigScope.Shared),
            SkillInfo("code-review", "Review a diff for bugs and style.", userInvocable = true, modelInvocable = false, scope = ConfigScope.External),
        ),
        mcp = listOf(
            McpServerInfo("github", url = "https://api.githubcopilot.com/mcp/", headers = mapOf("Authorization" to "Bearer \${GITHUB_TOKEN}")),
            McpServerInfo("linear", url = "https://mcp.linear.app/mcp", auth = McpAuthStatus.Required),
            McpServerInfo("fs", ConfigScope.Shared, command = "npx", args = listOf("-y", "@modelcontextprotocol/server-filesystem", "~/notes"), approval = "ask"),
        ),
    )
    val settings = SettingsUi(
        SettingsState(
            Route.Settings(AgentId("main"), SettingsSection.Routines, "r1"), config, routines,
            runs = listOf(SessionInfo(SessionId("20260920-090000-ab12"), AgentId("main"), "Morning brief"), SessionInfo(SessionId("20260919-090000-cd34"), AgentId("main"), "Morning brief")),
            skill = SkillDetails(config.skills!!.first(), "---\nname: weekly-review\ndescription: Run the Friday review.\n---\n\n1. List open loops.\n2. Check next week's calendar.\n", listOf("checklist.md")),
            mcpTest = McpTestResult(listOf("search_issues", "create_issue", "get_pull_request")),
        ),
        agents, now,
    )

    val modelCatalog = ModelsCatalog(listOf(
        ProviderModels("codex", "ChatGPT / Codex", listOf(ModelInfo("gpt-5.6-sol", "GPT-5.6-Sol", listOf("low", "medium", "high"), "medium", tier = ModelTier.Frontier))),
        ProviderModels("local", "Local models", listOf(ModelInfo("custom-local", "Local model", emptyList(), tier = ModelTier.Small))),
    ))
    fun settingsAt(route: Route.Settings) = settings.copy(state = settings.state.copy(route = route, models = modelCatalog))

    /** Scenes render on the AWT thread, where desktop Compose dispatches effects. */

    /** The rail of Agents and the shown Agent's column, beside a Session and alone as the phone's home screen. */

    /** Accepted Owner rail v4 with fixed dates and real screen content, including the inspector's phone states. */

    /** What the Agent waits on, in place of the chat input: morphed Composer on phones, tray over it on desktop. */
    fun renderRequests(form: PendingInteraction.Questions) {
        val shell = ToolIdentity(PluginInstanceId("kinuvo.exec"), "shell")
        val approval = PendingInteraction.Approval(InteractionId("a1"), ToolCallId("t1"), "shell", """{"command":"git push origin feat/request-composer"}""", "git push", Risk.High, "Pushes commits to a remote", identity = shell)
        val takeover = PendingInteraction.Questions(InteractionId("q2"), ToolCallId("t2"), "Take over Browser: Sign in to GitHub.", listOf(Question("note", "Note")), ScreenRef("browser", "b1"))
        val push = ChatItem.ToolCall("t1", ToolCallId("t1"), "shell", approval.args, identity = shell, approval = approval)
        val ask = ChatItem.ToolCall("t3", ToolCallId("c1"), "ask_user", "{}", questions = form)
        val hand = ChatItem.ToolCall("t2", ToolCallId("t2"), "request_takeover", """{"reason":"Sign in to GitHub"}""", questions = takeover)
        val talk = listOf(ChatItem.User("u1", "Push the branch and open the release PR."), ChatItem.Assistant("a1", "Tests are green. I'll push the branch next."))
        val approving = state.copy(items = talk + push, running = false, pending = listOf(approval, form))
        val asking = state.copy(items = talk + ask, running = false, pending = listOf(form))
        val handing = state.copy(items = talk + hand, running = false, pending = listOf(takeover))
        fun chat(name: String, width: Int, height: Int, dark: Boolean, chat: ChatState) =
            render(name, width, height) { KinuvoTheme(dark = dark) { ChatContent(chat, ConnectionState.Connected("x"), null, ChatActions()) } }
        chat("request-approval-phone", 390, 844, false, approving)
        chat("request-approval-desktop-dark", 1100, 760, true, approving)
        chat("request-form-phone-dark", 390, 844, true, asking)
        chat("request-form-desktop", 1100, 900, false, asking)
        chat("request-approval-voice-phone", 390, 844, true, approving.copy(voice = VoiceChatState(VoicePhase.Listening, heard = "Go ahead and push")))
        chat("request-approval-notice-phone", 390, 844, false, approving.copy(dictation = DictationState(error = "Microphone unavailable")))
        chat("request-takeover-phone", 390, 844, false, handing)
        chat("request-takeover-desktop-dark", 1100, 760, true, handing)
        val connect = PendingInteraction.Connect(InteractionId("c1"), ToolCallId("t4"), AgentId("main"), "Picsart", site = "api.picsart.com")
        val login = ChatItem.ToolCall("t4", ToolCallId("t4"), "mcp_login", """{"name":"Picsart"}""", connect = connect)
        val connecting = state.copy(items = talk + login, running = false, pending = listOf(connect))
        val url = "https://auth.picsart.com/api/oauth2/authorize?response_type=code"
        chat("request-connect-phone", 390, 844, false, connecting)
        chat("request-connect-signing-in-phone-dark", 390, 844, true, connecting.copy(connecting = mapOf(connect.id to ConnectState.SigningIn(url))))
        chat("request-connect-paste-phone", 390, 844, false, connecting.copy(connecting = mapOf(connect.id to ConnectState.AwaitingPaste(url))))
        chat("request-connect-failed-desktop", 1100, 760, false, connecting.copy(connecting = mapOf(connect.id to ConnectState.Failed(url, "Picsart didn't accept the sign-in. Try again."))))
        val linked = PendingInteraction.Questions(InteractionId("q3"), ToolCallId("t5"), "Sign in to Picsart", listOf(
            Question("address", "Open this link and sign in: $url&client_id=dcr-8495ecb5&state=NQD0B6FEEl2Jq8p0\n\nPaste the address your browser ends on.", QuestionKind.LongText, required = true)))
        chat("request-form-link-phone", 390, 844, false, state.copy(items = talk + ChatItem.ToolCall("t5", ToolCallId("t5"), "ask_user", "{}", questions = linked), running = false, pending = listOf(linked)))
    }

    /** Tool calls and reasoning grouped into compact rows, at iPhone width. */
    fun renderSteps() {
        val think = ChatItem.Reasoning("r1", "Checking git status and open PRs before summarising.")
        val status = ChatItem.ToolCall("t1", ToolCallId("t1"), "shell", """{"command":"git status --short"}""", result = " M core/src/Harness.kt", identity = ToolIdentity(PluginInstanceId("kinuvo.exec"), "shell"))
        val prs = ChatItem.ToolCall("t2", ToolCallId("t2"), "github__list_pull_requests", """{"repo":"harness"}""", result = "[]", identity = ToolIdentity(PluginInstanceId("kinuvo.mcp", "shared/github"), "list_pull_requests"))
        val read = ChatItem.ToolCall("t3", ToolCallId("t3"), "read_file", """{"path":"DESIGN.md"}""", result = "# Kinuvo")
        val failed = ChatItem.ToolCall("t4", ToolCallId("t4"), "shell", """{"command":"./gradlew :server:core:jvmTest"}""", result = "exit 1: 2 tests failed", isError = true, identity = ToolIdentity(PluginInstanceId("kinuvo.exec"), "shell"))
        val fetch = ChatItem.ToolCall("t5", ToolCallId("t5"), "web_fetch", """{"url":"https://kotlinlang.org"}""", result = "ok")
        val push = ChatItem.ToolCall(
            "t6", ToolCallId("t6"), "shell", """{"command":"git push origin tier1"}""", identity = ToolIdentity(PluginInstanceId("kinuvo.exec"), "shell"),
            approval = PendingInteraction.Approval(InteractionId("a1"), ToolCallId("t6"), "shell", """{"command":"git push origin tier1"}""", "git push", Risk.High, "Pushes to a remote"),
        )
        val items = listOf(
            ChatItem.User("u1", "What's uncommitted, and are the tests green?"),
            think, status, prs, read,
            ChatItem.Assistant("a1", "One modified file, `Harness.kt`, and no open PRs. Running the tests next."),
            failed, fetch,
            ChatItem.Assistant("a2", "Two tests fail in `core`. Want me to push the branch anyway?"),
            ChatItem.Reasoning("r2", "The user asked to push; that needs approval."), push,
        )
        val phone = state.copy(items = items, running = false, pending = listOfNotNull(push.approval))
        render("chat-steps-phone", 390, 844) { KinuvoTheme(dark = false) { ChatContent(phone, ConnectionState.Connected("x"), null, ChatActions()) } }
        val running = state.copy(items = items.take(4) + status.copy(id = "t7", callId = ToolCallId("t7"), args = """{"command":"git diff --stat HEAD~3"}""", result = null), running = true)
        render("chat-steps-running-dark", 390, 600) { KinuvoTheme(dark = true) { ChatContent(running, ConnectionState.Connected("x"), null, ChatActions()) } }
        render("chat-steps-expanded", 390, 520) {
            KinuvoTheme(dark = false) {
                Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    StepsView(ChatRow.Steps(listOf(think, status, prs, read)), active = false, initiallyExpanded = true)
                    StepsView(ChatRow.Steps(listOf(failed, fetch)), active = false, initiallyExpanded = true)
                }
            }
        }
    }

    val board = BoardUi(
        BoardState(
            BoardData(
                lists = listOf(TaskListInfo("l1", "Errands", AgentId("main")), TaskListInfo("l2", "Travel", AgentId("research"))),
                tasks = listOf(
                    TaskInfo("t1", "l1", "Errands", "Buy a birthday present for Ana", due = "2026-10-08", assignee = AgentId("main")),
                    TaskInfo("t2", "l2", "Travel", "Book flights to Lisbon", "Under €300, window seat.", "2026-10-20", TaskStatus.InProgress, AgentId("research"), listOf(SessionId("s1"))),
                    TaskInfo("t3", "l2", "Travel", "Renew passport", "Kinuvo: Form drafted. Needs a new photo.", "2026-11-20", TaskStatus.Waiting, AgentId("research"), listOf(SessionId("s2"))),
                    TaskInfo("t4", "l1", "Errands", "Cancel the gym membership"),
                    TaskInfo("t5", "l1", "Errands", "Pay the electricity bill", status = TaskStatus.Done, assignee = AgentId("main")),
                ),
            ),
            showDone = true,
        ),
        listOf(agent, AgentInfo(AgentId("research"), "Researcher", "container")),
    )

    val ana = Note(
        "People/Ana García", "person", "Ana García",
        mapOf("relationship" to "landlord", "email" to "ana@example.com"),
        "Met at the viewing. Prefers WhatsApp. Landlord of [[Places/Flat 3B|Flat 3B]].\n\n## Timeline\n\n- 2026-09-02: Rent is due on the 1st\n- 2026-09-28: Fixing the boiler next week",
    )
    val knowledge = KnowledgeUi(
        KnowledgeState(
            Route.Knowledge(ana.ref),
            changes = listOf(
                KnowledgeChange("k1", 1_790_000_000_000L, "Ana García: 2026-09-28: Fixing the boiler next week", ana.ref, ana.title, AgentId("main"), SessionId("s1"), scope = "markdown:test", undo = kotlinx.serialization.json.JsonNull),
                KnowledgeChange("k2", 1_789_990_000_000L, "Created Lisbon trip", "Projects/Lisbon trip", "Lisbon trip", AgentId("research"), scope = "markdown:test", undo = kotlinx.serialization.json.JsonNull),
                KnowledgeChange("k3", 1_789_900_000_000L, "2026-09-29: Called Mum", "Journal/2026-09-29", "2026-09-29", AgentId("main"), undone = true, scope = "markdown:test", undo = kotlinx.serialization.json.JsonNull),
            ),
            note = ana,
        ),
        listOf(agent),
        now = 1_790_000_600_000L,
    )

    fun render(name: String, width: Int, height: Int, content: @Composable () -> Unit) = javax.swing.SwingUtilities.invokeAndWait {
        ImageComposeScene(width * 2, height * 2, Density(2f), coroutineContext = Dispatchers.Main, content = content).use { scene ->
            repeat(5) { scene.render(it * 500_000_000L) }
            val image = scene.render(3_000_000_000L)
            File(out, "$name.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        }
    }
}

val ScreenshotGallery by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ScreenshotTestFixture() } asContextForEach {

        test("generated image in chat") {
            with(it) {
                val bitmap = BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB)
                bitmap.createGraphics().apply {
                    color = AwtColor(20, 80, 110); fillRect(0, 0, 320, 200)
                    color = AwtColor(240, 190, 80); fillOval(110, 50, 100, 100); dispose()
                }
                val bytes = ByteArrayOutputStream().also { ImageIO.write(bitmap, "png", it) }.toByteArray()
                val attachment = Attachment("generated", "generated-1.png", "image/png", bytes.size)
                val item = ChatItem.ToolCall("image", ToolCallId("image"), "generate_image", "{}", result = "Image attachment: generated", attachments = listOf(attachment))
                render("chat-generated-image", 420, 860) {
                    KinuvoTheme(dark = true) {
                        ChatContent(state.copy(items = listOf(ChatItem.User("user", "Draw a golden sun"), item), running = false),
                            ConnectionState.Connected("x"), null, ChatActions(downloads = mapOf(attachment.id to AttachmentData(attachment, Base64.encode(bytes)))))
                    }
                }
            }
        }

        test("background report in chat") {
            with(it) {
                val report = ChatItem.ToolReport("report", "shell", ToolCallId("call"), "[bg1 exit 0] ./gradlew :server:core:jvmTest\n[ 277 tests successful ]\n[ 0 tests failed ]")
                render("chat-tool-report", 420, 620) {
                    KinuvoTheme(dark = true) {
                        ChatContent(state.copy(items = listOf(ChatItem.User("user", "Run the core tests"), ChatItem.Assistant("started", "Started the tests in the background."), report,
                            ChatItem.Assistant("done", "All 277 core tests passed.")), running = false), ConnectionState.Connected("x"), null, ChatActions())
                    }
                }
            }
        }

        test("generating image in chat") {
            with(it) {
                val item = ChatItem.ToolCall("image", ToolCallId("image"), "generate_image", "{}")
                render("chat-generating-image", 420, 860) {
                    KinuvoTheme(dark = true) {
                        ChatContent(state.copy(items = listOf(ChatItem.User("user", "Draw a golden sun"), item), running = true), ConnectionState.Connected("x"), null, ChatActions())
                    }
                }
            }
        }

        test("render tool result preview") {
            with(it) {
                render("tool-result-preview-phone", 390, 420) {
                    KinuvoTheme(dark = true) {
                        Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp)) {
                            kinuvo.ui.design.CodeBlock("HTTP 200\n\n" + "Caption text from the fetched page.\n".repeat(30), language = "result", previewChars = 200)
                        }
                    }
                }
            }
        }

        test("render screens") {
            with(it) {
                val waiting = state.copy(pending = listOf(state.items.filterIsInstance<ChatItem.ToolCall>().firstNotNullOf { it.approval }))
                render("chat-wide-light", 1200, 900) { KinuvoTheme(dark = false) { ChatContent(waiting, ConnectionState.Connected("x"), usage, ChatActions()) } }
                render("chat-wide-dark", 1200, 900) { KinuvoTheme(dark = true) { ChatContent(waiting, ConnectionState.Disconnected("x"), usage, ChatActions()) } }
                val defaults = AgentSettings("gpt-5.6-sol", "medium", "default", "host")
                render("composer-dark", 390, 152) {
                    KinuvoTheme(dark = true) {
                        Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(12.dp)) {
                            Composer(false, {}, {}, placeholder = "Chat with Kinuvo",
                                controls = { ComposerSettings(SessionSettings(), defaults, ModelsCatalog(listOf(ProviderModels("codex", "ChatGPT / Codex", listOf(ModelInfo(defaults.model))))), {}) })
                        }
                    }
                }
                val file = UploadAttachmentParams("journal.md", kotlin.io.encoding.Base64.encode("Today's workout".encodeToByteArray()))
                val png = ByteArrayOutputStream().also { ImageIO.write(BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB), "png", it) }.toByteArray()
                val photo = UploadAttachmentParams("screenshot.png", kotlin.io.encoding.Base64.encode(png))
                render("chat-attachments", 420, 860) {
                    KinuvoTheme(dark = true) {
                        ChatContent(state.copy(running = false, defaults = defaults, attachments = listOf(PendingAttachment("draft", file), PendingAttachment("photo", photo)), items = listOf(ChatItem.User("attached", "Can you check this?", attachments = listOf(Attachment("file", "sleep.pdf", "application/pdf", 12000))))), ConnectionState.Connected("x"), null, ChatActions())
                    }
                }
                render("attachment-preview", 400, 800) {
                    KinuvoTheme(dark = true) { ChatContent(state.copy(preview = AttachmentPreview(Attachment("notes", "notes.md", "text/plain", 40), kotlin.io.encoding.Base64.encode("# Notes\n\nSome **bold** text\n\n- one\n- two".encodeToByteArray()))), ConnectionState.Connected("x"), null, ChatActions()) }
                }
                render("composer-light", 390, 152) {
                    KinuvoTheme(dark = false) {
                        Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(12.dp)) {
                            Composer(false, {}, {}, placeholder = "Chat with Kinuvo",
                                controls = { ComposerSettings(SessionSettings(), defaults, ModelsCatalog(listOf(ProviderModels("codex", "ChatGPT / Codex", listOf(ModelInfo(defaults.model))))), {}) })
                        }
                    }
                }
                render("chat-session-settings", 390, 844) { KinuvoTheme(dark = false) { ChatContent(state.copy(running = false, defaults = defaults, models = ModelsCatalog(listOf(ProviderModels("codex", "ChatGPT / Codex", listOf(ModelInfo("gpt-5.6-sol"), ModelInfo("gpt-5.6-mini"))))), settings = SessionSettings(reasoning = "high")), ConnectionState.Connected("x"), null, ChatActions()) } }
                render("chat-narrow", 420, 860) { KinuvoTheme(dark = false) { ChatContent(state.copy(running = false), ConnectionState.Connected("x"), null, ChatActions()) } }
                render("chat-phone", 400, 860) {
                    KinuvoTheme(dark = true) {
                        androidx.compose.runtime.CompositionLocalProvider(com.composables.ui.theme.LocalInteractionMode provides com.composables.ui.theme.InteractionMode.Touch) {
                            ChatContent(state.copy(running = false), ConnectionState.Connected("x"), null, ChatActions(), onToggleShell = {})
                        }
                    }
                }
                render("chat-empty", 1200, 700) { KinuvoTheme(dark = true) { ChatContent(state.copy(items = emptyList(), running = false, selected = null, info = null), ConnectionState.Connected("x"), usage, ChatActions()) } }
                render("settings-wide", 1280, 860) { KinuvoTheme(dark = false) { SettingsContent(settings, SettingsActions()) } }
                for ((name, restricted, error) in listOf(
                    Triple("restricted", true, null),
                    Triple("error", false, "The Server took too long to respond. Try again."),
                    Triple("empty", false, null),
                )) render("routines-$name", 420, 760) {
                    val ui = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Routines))
                    KinuvoTheme(dark = true) {
                        SettingsContent(ui.copy(management = !restricted, state = ui.state.copy(routines = if (name == "empty") emptyList() else null, routinesError = error)), SettingsActions(), sidebar = false)
                    }
                }
                render("settings-tasks-management", 420, 760) {
                    val ui = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Tasks))
                    KinuvoTheme(dark = true) { SettingsContent(ui.copy(management = false, state = ui.state.copy(tasks = null, errors = listOf(ManagementAccessMessage))), SettingsActions(), sidebar = false) }
                }
                render("settings-voice-management", 420, 760) {
                    KinuvoTheme(dark = true) { kinuvo.ui.settings.DetailPane(null, "Voice") { kinuvo.ui.design.LoadFailure(ManagementAccessMessage) {} } }
                }
                render("settings-medium-dark", 900, 760) { KinuvoTheme(dark = true) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Routines)), SettingsActions()) } }
                render("settings-narrow-detail", 420, 860) { KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Routines, "heartbeat")), SettingsActions()) } }
                render("settings-narrow-sections", 420, 860) { KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"))), SettingsActions()) } }
                render("settings-providers", 1280, 760) {
                    val providers = listOf(
                        kinuvo.protocol.model.ProviderInfo("codex", "ChatGPT / Codex", kinuvo.protocol.model.ProviderAccount(false)),
                        kinuvo.protocol.model.ProviderInfo("apple", "Apple · On device"),
                        ProviderInfo("openai", "OpenAI API", apiKey = ProviderApiKeyStatus(false, "macOS Keychain")),
                    )
                    val ui = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Providers))
                    KinuvoTheme(dark = false) { SettingsContent(ui.copy(state = ui.state.copy(providers = providers, deviceCode = "codex" to kinuvo.protocol.model.DeviceCode("https://auth.openai.com/codex/device", "ABCD-1234", 0))), SettingsActions()) }
                }
                for ((name, account) in listOf("signed-out" to kinuvo.protocol.model.ProviderAccount(false),
                    "plan" to kinuvo.protocol.model.ProviderAccount(true, "alex@example.com", usesChatGptPlan = true),
                    "blocked" to kinuvo.protocol.model.ProviderAccount(true, "alex@example.com", usesChatGptPlan = true, planAllowed = false))) render("settings-providers-chatgpt-$name", 420, 900) {
                    val providers = listOf(kinuvo.protocol.model.ProviderInfo("codex", "ChatGPT / Codex", account, browserSignIn = true),
                        ProviderInfo("openai", "OpenAI API", apiKey = ProviderApiKeyStatus(false, "macOS Keychain")))
                    val ui = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Providers))
                    KinuvoTheme(dark = false) { SettingsContent(ui.copy(state = ui.state.copy(providers = providers)), SettingsActions()) }
                }
                render("settings-compatible-providers", 900, 1050) {
                    val providers = listOf(
                        ProviderInfo("hosted-models", "Hosted models", apiKey = ProviderApiKeyStatus(false, "Server keychain")),
                        ProviderInfo("local-models", "Local models"),
                    )
                    val ui = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Providers))
                    KinuvoTheme(dark = false) { SettingsContent(ui.copy(state = ui.state.copy(providers = providers)), SettingsActions()) }
                }
                render("settings-provider-key", 900, 850) {
                    val ui = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Providers))
                    val key = ProviderApiKeyStatus(true, "~/.kinuvo/credentials/openai-reference (reference only)", true, "\${pass://Kinuvo/OpenAI/api key}")
                    val state = ui.state.copy(providers = listOf(ProviderInfo("openai", "OpenAI API", apiKey = key)), secrets = listOf(SecretProviderStatus("pass", "Proton Pass", installed = true, connected = true)))
                    KinuvoTheme(dark = false) { SettingsContent(ui.copy(state = state), SettingsActions()) }
                }
                render("settings-agent", 1280, 1000) { KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Agent)), SettingsActions()) } }
                render("settings-agent-phone", 420, 1100) { KinuvoTheme(dark = true) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Agent)), SettingsActions()) } }
                render("settings-agent-tools", 1280, 1100) { KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Tools)), SettingsActions()) } }
                render("settings-agent-workspace-phone", 420, 900) { KinuvoTheme(dark = true) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Workspace)), SettingsActions()) } }
                val ssh = config.copy(details = config.details!!.copy(settings = config.details!!.settings.copy(exec = "ssh", workspace = listOf("/srv/app"), ssh = SshSettings("build.local", "alex"))))
                val tested = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Workspace)).let { it.copy(state = it.state.copy(config = ssh,
                    execTest = ExecTestResult("build.local", listOf(".git/", "README.md", "src/"), "git status -s", " M src/main.kt\n", 0)),
                    capabilities = ServerCapabilities("s", integrations = mapOf(Integration.Exec.name to setOf("host", "container", "ssh")))) }
                val mobile = ServerCapabilities("phone", setOf(ServerFeature.Mcp, ServerFeature.Tasks, ServerFeature.Knowledge, ServerFeature.Skills, ServerFeature.Routines),
                    integrations = mapOf(Integration.Mcp.name to setOf("http"), Integration.Tasks.name to setOf("local"), Integration.Knowledge.name to setOf("markdown")))
                render("settings-mobile-server-mcp-new", 1280, 1100) {
                    KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Mcp, editing = true)).copy(capabilities = mobile), SettingsActions()) }
                }
                val hub = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Hub)).let { ui ->
                    ui.copy(state = ui.state.copy(configs = mapOf(AgentId("main") to config.copy(mcp = config.mcp!!.map { if (it.name == "fs") it.copy(agents = listOf(AgentId("main"))) else it })),
                        serverRules = TrustRules(deny = DenyRules(tools = listOf("skill_manage"), shell = listOf("rm -rf*")))),
                        capabilities = ServerCapabilities("s", setOf(ServerFeature.Mcp, ServerFeature.Skills, ServerFeature.Routines)))
                }
                render("settings-tool-hub", 1280, 1700) { KinuvoTheme(dark = false) { SettingsContent(hub, SettingsActions()) } }
                render("settings-mcp-catalog", 1280, 1100) {
                    KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Mcp, presetItem(McpCatalog.first { it.id == "gmail" }), editing = true)), SettingsActions()) }
                }
                render("settings-agent-workspace-ssh", 1280, 1300) { KinuvoTheme(dark = false) { SettingsContent(tested, SettingsActions()) } }
                render("settings-new-agent", 900, 700) { KinuvoTheme(dark = true) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Agent, editing = true)), SettingsActions()) } }
                render("settings-routine-form", 1280, 900) { KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Routines, "r1", editing = true)), SettingsActions()) } }
                render("settings-skills", 1280, 860) { KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Skills, "Agent/weekly-review")), SettingsActions()) } }
                render("settings-skill-new", 420, 860) { KinuvoTheme(dark = true) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Skills, editing = true)), SettingsActions()) } }
                render("settings-mcp", 1280, 860) { KinuvoTheme(dark = true) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Mcp, "Agent/github")), SettingsActions()) } }
                render("settings-mcp-signin", 1280, 860) {
                    val signingIn = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Mcp, "Agent/linear"))
                    KinuvoTheme(dark = false) { SettingsContent(signingIn.copy(state = signingIn.state.copy(mcpTest = null, signInUrl = "https://mcp.linear.app/authorize?response_type=code&client_id=kinuvo&state=…")), SettingsActions()) }
                }
                render("settings-mcp-form", 1280, 960) { KinuvoTheme(dark = false) { SettingsContent(settingsAt(Route.Settings(AgentId("main"), SettingsSection.Mcp, "Shared/fs", editing = true)), SettingsActions()) } }
                render("chat-routine-turn", 1000, 600) {
                    KinuvoTheme(dark = false) {
                        ChatContent(state.copy(items = listOf(ChatItem.User("u1", "Summarize my unread email.", "Morning brief"), ChatItem.Assistant("a1", "Three new emails; nothing urgent."))), ConnectionState.Connected("x"), null, ChatActions())
                    }
                }
                val form = PendingInteraction.Questions(InteractionId("q1"), ToolCallId("c1"), "Plan the Lisbon trip", listOf(
                    Question("dates", "When do you leave?", QuestionKind.Date, required = true),
                    Question("budget", "Budget", QuestionKind.Single, listOf("Under €300", "€300–600", "Flexible"), default = listOf("Under €300")),
                    Question("extras", "Also book", QuestionKind.Multi, listOf("Hotel", "Airport transfer", "Restaurant"), default = listOf("Hotel")),
                    Question("window", "Window seat?", QuestionKind.YesNo),
                    Question("notes", "Anything else?", QuestionKind.LongText, placeholder = "Dietary needs, people coming…"),
                ))
                val asking = """{"title":"Plan the Lisbon trip","questions":[{"id":"budget","label":"Budget","kind":"single","options":["Under €300","Flexible"]},{"id":"extras","label":"Also book","kind":"multi","options":["Hotel","Car"]}]}"""
                val cards = listOf(
                    ChatItem.ToolCall("t1", ToolCallId("c0"), "ask_user", asking, """{"budget":"Flexible","extras":["Hotel","Car"]}"""),
                    ChatItem.ToolCall("t2", ToolCallId("c2"), "artifact", """{"action":"create","title":"Lisbon options"}""", """{"id":"lisbon-options-3f2a","title":"Lisbon options","type":"html"}"""),
                    ChatItem.ToolCall("t3", ToolCallId("c1"), "ask_user", "{}", questions = form),
                )
                render("chat-ask-user", 1000, 1100) { KinuvoTheme(dark = false) { ChatContent(state.copy(items = cards), ConnectionState.Connected("x"), null, ChatActions()) } }
                render("chat-ask-user-dark", 420, 1200) { KinuvoTheme(dark = true) { ChatContent(state.copy(items = cards), ConnectionState.Connected("x"), null, ChatActions()) } }
                renderSteps()
                renderRequests(form)
                val artifacts = ArtifactsState(
                    Route.Artifacts("plan-1"),
                    all = listOf(
                        ArtifactInfo("plan-1", "Lisbon plan", "md", AgentId("main"), SessionId("s1"), 1_790_000_000_000L, 1_790_000_300_000L),
                        ArtifactInfo("flights-2", "Flight prices", "csv", AgentId("research"), null, 1_789_990_000_000L, 1_789_990_000_000L),
                        ArtifactInfo("chart-3", "Spending chart", "html", AgentId("main"), null, 1_789_900_000_000L, 1_789_900_000_000L),
                    ),
                    open = ArtifactData(ArtifactInfo("plan-1", "Lisbon plan", "md", AgentId("main"), SessionId("s1"), 1_790_000_000_000L, 1_790_000_300_000L), "# Lisbon\n\n- Flights under €300\n- Hotel near Alfama"),
                )
                val team = listOf(agent, AgentInfo(AgentId("research"), "Researcher", "container"))
                render("artifacts-wide", 1280, 800) { KinuvoTheme(dark = false) { ArtifactsContent(artifacts, team, 1_790_000_600_000L, ArtifactsActions()) } }
                val editing = artifacts.copy(draft = ArtifactDraft("# Lisbon\n\n- Flights under €250\n- Hotel near Alfama", 1_790_000_300_000L))
                render("artifacts-editing", 1280, 800) { KinuvoTheme(dark = false) { ArtifactsContent(editing, team, 1_790_000_600_000L, ArtifactsActions()) } }
                render("artifacts-editing-stale", 1280, 800) { KinuvoTheme(dark = false) { ArtifactsContent(editing.copy(draft = editing.draft?.copy(base = 1L)), team, 1_790_000_600_000L, ArtifactsActions()) } }
                render("artifacts-full-screen", 1280, 800) { KinuvoTheme(dark = false) { ArtifactsContent(artifacts.copy(route = Route.Artifacts("plan-1", fullScreen = true)), team, 1_790_000_600_000L, ArtifactsActions()) } }
                render("nav-phone-artifacts", 390, 844) {
                    KinuvoTheme(dark = true) { CompositionLocalProvider(LocalInteractionMode provides InteractionMode.Touch, LocalHomeChrome provides HomeChrome({}, wide = false)) {
                        ArtifactsContent(artifacts.copy(route = Route.Artifacts()), team, 1_790_000_600_000L, ArtifactsActions())
                    } }
                }
                render("artifacts-narrow-open", 420, 860) { KinuvoTheme(dark = true) { CompositionLocalProvider(LocalInteractionMode provides InteractionMode.Touch) { ArtifactsContent(artifacts, team, 1_790_000_600_000L, ArtifactsActions(onBack = {})) } } }
                render("artifacts-narrow-editing", 420, 860) { KinuvoTheme(dark = false) { CompositionLocalProvider(LocalInteractionMode provides InteractionMode.Touch) { ArtifactsContent(editing, team, 1_790_000_600_000L, ArtifactsActions(onBack = {})) } } }
                render("artifacts-narrow-list", 420, 860) { KinuvoTheme(dark = true) { ArtifactsContent(artifacts.copy(route = Route.Artifacts()), team, 1_790_000_600_000L, ArtifactsActions(onBack = {})) } }
                startKinuvo(module { single<Preferences> { object : Preferences {
                    private val values = mutableMapOf<String, String>()
                    override fun get(key: String) = values[key]
                    override fun set(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
                    override fun clear() = values.clear()
                } } })
                try {
                    render("connect", 900, 700) { KinuvoApp() }
                } finally {
                    stopKoin()
                }
            }
        }

        test("render windows settings") {
            with(it) {
                val capabilities = ServerCapabilities("windows", setOf(ServerFeature.Shell, ServerFeature.Tasks), platform = Platform.Windows, integrations = mapOf(
                    Integration.Exec.name to setOf("host", "container", "ssh"), Integration.Tasks.name to setOf("local"), Integration.Secrets.name to setOf("pass")))
                val windows = settingsAt(Route.Settings(AgentId("main"), SettingsSection.Workspace)).let { ui -> ui.copy(
                    state = ui.state.copy(config = config.copy(details = config.details!!.copy(settings = config.details!!.settings.copy(workspace = emptyList())))),
                    capabilities = capabilities,
                ) }
                render("settings-agent-workspace-windows", 1280, 1000) { KinuvoTheme(dark = false) { SettingsContent(windows, SettingsActions()) } }
                val tasks = windows.copy(state = windows.state.copy(route = Route.Settings(AgentId("main"), SettingsSection.Tasks), tasks = TasksSetup(TasksSettings(), listOf(SettingsProvider("local", "Kinuvo (built in)"))), providerLists = mapOf("local" to emptyList())))
                render("settings-tasks-windows", 1280, 860) { KinuvoTheme(dark = false) { SettingsContent(tasks, SettingsActions()) } }
                val secrets = windows.copy(state = windows.state.copy(route = Route.Settings(AgentId("main"), SettingsSection.Secrets), secrets = listOf(
                    SecretProviderStatus("pass", "Proton Pass", installed = true, tokenStorage = "Windows secure storage"))))
                render("settings-secrets-windows", 900, 760) { KinuvoTheme(dark = false) { SettingsContent(secrets, SettingsActions()) } }
            }
        }

        test("render reflection review") {
            with(it) {
                val args = kotlinx.serialization.json.buildJsonObject {
                    put("action", kotlinx.serialization.json.JsonPrimitive("update"))
                    put("ref", kotlinx.serialization.json.JsonPrimitive("project-1"))
                    put("append", kotlinx.serialization.json.JsonPrimitive("The release is planned for Friday."))
                    put("under", kotlinx.serialization.json.JsonPrimitive("Timeline"))
                }
                val proposal = ReflectionProposal("p1", "knowledge", args, "Keep the confirmed release date with the project.",
                    "user-0: release on Friday", note = Note("project-1", "project", "Kinuvo", body = "A personal AI assistant."), scope = "markdown")
                val skillArgs = kotlinx.serialization.json.buildJsonObject {
                    put("action", kotlinx.serialization.json.JsonPrimitive("create"))
                    put("name", kotlinx.serialization.json.JsonPrimitive("release-check"))
                    put("content", kotlinx.serialization.json.JsonPrimitive("---\nname: release-check\ndescription: Verify a release\n---\nRun the release checks before publishing."))
                }
                for (dark in listOf(false, true)) {
                    render("reflection-memory-${if (dark) "dark" else "light"}", 420, 650) {
                        KinuvoTheme(dark = dark) {
                            Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp)) {
                                ReflectionView(ChatItem.Reflection("memory", ReflectionResult(memory = 1, userNotes = 2, memoryChanges = listOf(
                                    ReflectionMemoryChange("memory", "", "- Give concrete examples\n"),
                                    ReflectionMemoryChange("user", "- Lives in Cork\n- Likes tea\n", "- Lives in Dublin\n- Likes tea\n"),
                                    ReflectionMemoryChange("user", "- Lives in Dublin\n- Likes tea\n", "- Lives in Dublin\n"),
                                ))), initiallyExpanded = true)
                            }
                        }
                    }
                    render("reflection-review-${if (dark) "dark" else "light"}", 420, 650) {
                        KinuvoTheme(dark = dark) {
                            Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp)) {
                                ReflectionView(ChatItem.Reflection("r1", ReflectionResult(memory = 1, proposals = listOf(proposal))), initiallyExpanded = true)
                            }
                        }
                    }
                    render("reflection-conventions-${if (dark) "dark" else "light"}", 420, 650) {
                        val conventions = proposal.copy(id = "conventions", tool = "conventions", note = null, scope = "markdown",
                            args = kotlinx.serialization.json.buildJsonObject {
                                put("action", kotlinx.serialization.json.JsonPrimitive("edit"))
                                put("content", kotlinx.serialization.json.JsonPrimitive("Keep project Notes.\nCities stay in their project Notes."))
                            }, conventionsBefore = "Keep project Notes.", reason = "Keep cities with their projects.", evidence = "User: Don't make Notes for cities")
                        KinuvoTheme(dark = dark) {
                            Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp)) {
                                ReflectionView(ChatItem.Reflection("conventions", ReflectionResult(proposals = listOf(conventions))), initiallyExpanded = true)
                            }
                        }
                    }
                    render("reflection-revised-${if (dark) "dark" else "light"}", 420, 650) {
                        KinuvoTheme(dark = dark) {
                            Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp)) {
                                ReflectionView(ChatItem.Reflection("revised", ReflectionResult(proposals = listOf(proposal)),
                                    reviews = mapOf(proposal.id to true), revised = setOf(proposal.id)), initiallyExpanded = true)
                            }
                        }
                    }
                    render("reflection-skill-${if (dark) "dark" else "light"}", 420, 650) {
                        KinuvoTheme(dark = dark) {
                            Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp)) {
                                ReflectionView(ChatItem.Reflection("r2", ReflectionResult(proposals = listOf(proposal.copy(id = "p2", tool = "skill_manage", args = skillArgs,
                                    reason = "Reuse the verified release workflow.", evidence = "check-1: release checks passed", note = null, scope = null)))), initiallyExpanded = true)
                            }
                        }
                    }
                    render("reflection-skill-edit-${if (dark) "dark" else "light"}", 420, 650) {
                        val before = "---\nname: release-check\ndescription: Verify a release\n---\nRun the release checks before publishing."
                        val edit = kotlinx.serialization.json.buildJsonObject {
                            put("action", kotlinx.serialization.json.JsonPrimitive("edit"))
                            put("name", kotlinx.serialization.json.JsonPrimitive("release-check"))
                            put("content", kotlinx.serialization.json.JsonPrimitive("$before\n\n## Pitfalls\n- Tag after the changelog is merged."))
                        }
                        KinuvoTheme(dark = dark) {
                            Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp)) {
                                ReflectionView(ChatItem.Reflection("r3", ReflectionResult(proposals = listOf(proposal.copy(id = "p3", tool = "skill_manage", args = edit, skillBefore = before,
                                    reason = "Tagging early broke the release.", evidence = "user-4: the tag went out before the changelog merged, so the release notes were empty and we had to redo it", note = null, scope = null)))), initiallyExpanded = true)
                            }
                        }
                    }
                }
            }
        }

        test("render assistant footer") {
            with(it) {
                val state = ChatState(loaded = true, items = listOf(
                    ChatItem.User("user", "Show me a quick example."),
                    ChatItem.Assistant("step", "I'll put one together."),
                    ChatItem.ToolCall("tool", ToolCallId("tool"), "exec", "", "done"),
                    ChatItem.Assistant("reply", "Here is the **result**.\n\n```kotlin\nval greeting = \"Hello\"\n```", at = 1_790_000_000_000L),
                ))
                for (dark in listOf(false, true)) render("chat-footer-${if (dark) "dark" else "light"}", 420, 640) {
                    KinuvoTheme(dark = dark) { ChatContent(state, ConnectionState.Connected("x"), null, ChatActions()) }
                }
            }
        }

        test("render markdown source") {
            with(it) {
                for (dark in listOf(false, true)) render("markdown-source-${if (dark) "dark" else "light"}", 620, 900) {
                    KinuvoTheme(dark = dark) {
                        Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Markdown("""
                                # Heading one
                                ## Heading two
                                ### Heading three

                                A paragraph with **bold**, *italic*, ~~struck~~, `inline code` and [a link](https://example.com).

                                Another paragraph.

                                - First item
                                - Second item

                                1. Ordered item
                                2. Next item

                                ```kotlin
                                val message = "Hello"
                                println(message)
                                ```

                                | Name | Value |
                                | --- | --- |
                                | Parser | GFM |
                            """.trimIndent())
                            val draft = rememberTextFieldState("**Bold** and *italic* with `code`\n- List item")
                            Composer(false, {}, {}, state = draft)
                        }
                    }
                }
            }
        }

        test("render agent orb") {
            with(it) {
                val moods = listOf(OrbMood.Idle to 0f, OrbMood.Listening to 0.6f, OrbMood.Thinking to 0f, OrbMood.Speaking to 0.9f)
                render("agent-orb-dark", 720, 760) {
                    KinuvoTheme(dark = true) {
                        Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            for (ink in AvatarInk.take(4)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                moods.forEachIndexed { i, (mood, level) -> AgentOrb(ink, mood, level, Modifier.size(170.dp), time = 3f + i) }
                            }
                        }
                    }
                }
            }
        }

        test("render live call") {
            with(it) {
                val ink = AvatarInk[0]
                val listening = VoiceChatState(VoicePhase.Listening, live = true, inputLevel = 0.5f)
                val speaking = VoiceChatState(VoicePhase.Speaking, live = true, outputLevel = 0.8f, heard = "What's on my calendar tomorrow?", caption = "You have the dentist at ten, then lunch with Michelle at one. Want me to move the dentist?")
                fun call(name: String, voice: VoiceChatState, captions: Boolean = false) = render(name, 390, 844) {
                    KinuvoTheme(dark = true) { LiveCallScreen("Kinuvo", ink, voice, 134, captions, {}, {}, {}, {}, {}, time = 3f) }
                }
                call("live-call-listening-dark", listening)
                call("live-call-captions-dark", speaking, captions = true)
                call("live-call-thinking-dark", VoiceChatState(VoicePhase.Thinking, live = true))
                call("live-call-long-caption-dark", speaking.copy(caption = List(12) { "Then at ${it + 1} there's another meeting about the roadmap, budgets and hiring." }.joinToString(" ") + " Last words."), captions = true)
                call("live-call-muted-dark", listening.copy(paused = true))
                call("live-call-holding-dark", listening.copy(holding = true))
                render("live-call-light", 390, 844) { KinuvoTheme(dark = false) { LiveCallScreen("Kinuvo", AvatarInk[2], listening, 75, false, {}, {}, {}, {}, {}, time = 3f) } }
                val event = PendingInteraction.Approval(InteractionId("ap"), ToolCallId("t"), "calendar_update", """{"event":"Dentist","start":"2026-11-07T10:00"}""", reason = "Dentist → Friday, 10:00")
                render("live-call-approval-dark", 390, 844) {
                    KinuvoTheme(dark = true) { Box { LiveCallScreen("Kinuvo", ink, VoiceChatState(VoicePhase.Thinking, live = true), 182, false, {}, {}, {}, {}, {}, time = 3f); CallApprovalSheet("Kinuvo", event, {}, {}) } }
                }
                render("live-call-approval-shell-light", 390, 844) {
                    KinuvoTheme(dark = false) { Box { LiveCallScreen("Kinuvo", ink, listening, 40, false, {}, {}, {}, {}, {}, time = 3f); CallApprovalSheet("Kinuvo", event.copy(toolCallName = "shell", args = """{"command":"rm -rf build"}""", risk = Risk.High, reason = null, identity = ToolIdentity(PluginInstanceId("kinuvo.exec", "default"), "shell")), {}, {}) } }
                }
                render("live-call-approval-long-small-dark", 375, 560) {
                    KinuvoTheme(dark = true) { Box { LiveCallScreen("Kinuvo", ink, listening, 40, false, {}, {}, {}, {}, {}, time = 3f); CallApprovalSheet("Kinuvo", event.copy(args = (1..30).joinToString(",", "{", "}") { "\"field$it\":\"value $it\"" }, reason = "Update the event with a long list of changed fields that wraps across several lines of the sheet."), {}, {}) } }
                }
                val external = PendingInteraction.HarnessApproval(InteractionId("x1"), "Edit config.yaml", "Replace 3 lines in config.yaml", listOf(
                    ExternalApprovalOption("allow_always", "Always allow edits", "allow_always"), ExternalApprovalOption("allow_once", "Allow", "allow_once"), ExternalApprovalOption("reject_once", "Reject", "reject_once")))
                render("live-call-approval-external-dark", 390, 844) {
                    KinuvoTheme(dark = true) { Box { LiveCallScreen("Claude Code", AvatarInk[1], VoiceChatState(VoicePhase.Thinking, live = true), 95, false, {}, {}, {}, {}, {}, time = 3f); CallExternalApprovalSheet("Claude Code", external, {}, {}) } }
                }
                val afterCall = listOf(
                    ChatItem.User("u0", "Can you plan my week?"),
                    ChatItem.Assistant("a0", "Sure. Monday is clear in the morning, and Friday afternoon stays free for deep work."),
                    ChatItem.User("u1", "Move the Dentist appointment on Thursday to Friday at 10:00.", voice = true),
                    ChatItem.Assistant("a1", "Done: the dentist is now on Friday at 10:00."),
                    ChatItem.VoiceCall("c1", listOf(VoiceTurn(true, "What's on my calendar tomorrow?"), VoiceTurn(false, "The dentist at ten, then lunch with Michelle at one."), VoiceTurn(true, "Move the dentist to Friday."), VoiceTurn(false, "Done, it's Friday at ten.")), 0, 372_000),
                )
                render("chat-after-call-dark", 390, 844) {
                    KinuvoTheme(dark = true) { ChatContent(state.copy(items = afterCall, running = false), ConnectionState.Connected("x"), null, ChatActions()) }
                }
                val failed = VoiceChatState(VoicePhase.Off, live = true, error = "ChatGPT's usage limit is reached. It resets in 49 minutes.")
                call("live-call-error-dark", failed)
                render("live-call-strip-dark", 390, 844) {
                    KinuvoTheme(dark = true) {
                        val strips = remember { Strips() }
                        CompositionLocalProvider(LocalStrips provides strips) {
                            StripFrame(strips) { ChatContent(state.copy(items = afterCall, running = false), ConnectionState.Connected("x"), null, ChatActions()) }
                            StripHost(strips)
                            Strip("live-call", ink, {}) { CallStrip("Kinuvo", ink, speaking, 72, needsYou = false, onMute = {}, onEnd = {}) }
                        }
                    }
                }
                render("live-call-strip-states-dark", 390, 200) {
                    KinuvoTheme(dark = true) {
                        val strips = remember { Strips() }
                        CompositionLocalProvider(LocalStrips provides strips) {
                            Column(Modifier.fillMaxSize().background(color(backgroundColor))) { StripHost(strips) }
                            Strip("a", AvatarInk[2], {}, priority = 2) { CallStrip("Claude", AvatarInk[2], listening.copy(paused = true), 431, needsYou = true, onMute = {}, onEnd = {}) }
                            Strip("b", Color.Gray, {}, priority = 1) { CallStrip("Kinuvo", ink, failed, 0, needsYou = false, onMute = {}, onEnd = {}) }
                        }
                    }
                }
            }
        }

        test("render voice chat") {
            with(it) {
                val reply = "Hello Fernando! I'm Kinuvo, your assistant. We're chatting over voice right now, so think of me as someone you can talk things through with. How can I help you today?"
                val items = listOf(ChatItem.User("u", "Hello. Who are you?"), ChatItem.Assistant("a", reply))
                val defaults = AgentSettings("gpt-5.6-sol", "medium", "default", "host")
                val voice = state.copy(items = items, running = false, defaults = defaults, models = ModelsCatalog(listOf(ProviderModels("codex", "ChatGPT / Codex", listOf(ModelInfo("gpt-5.6-sol"))))))
                val speaking = VoiceChatState(VoicePhase.Speaking, spoken = mapOf("a" to reply.indexOf("so think")))
                render("voice-speaking-dark", 390, 844) { KinuvoTheme(dark = true) { ChatContent(voice.copy(voice = speaking), ConnectionState.Connected("x"), null, ChatActions()) } }
                render("voice-paused-light", 390, 844) { KinuvoTheme(dark = false) { ChatContent(voice.copy(voice = VoiceChatState(VoicePhase.Listening, paused = true)), ConnectionState.Connected("x"), null, ChatActions()) } }
                render("voice-listening-dark", 390, 844) {
                    KinuvoTheme(dark = true) { ChatContent(voice.copy(voice = VoiceChatState(VoicePhase.Listening, heard = "What's on my calendar")), ConnectionState.Connected("x"), null, ChatActions()) }
                }
                render("voice-holding-dark", 390, 844) {
                    KinuvoTheme(dark = true) { ChatContent(voice.copy(voice = VoiceChatState(VoicePhase.Listening, heard = "Let me think about", paused = true, holding = true)), ConnectionState.Connected("x"), null, ChatActions()) }
                }
            }
        }

        test("render request measurements") {
            with(it) {
                val metrics = kinuvo.protocol.usage.RequestMetrics("m1", 123, kinuvo.protocol.usage.RequestKind.Chat, "codex", "gpt-5.6-sol", "medium", 2340, 320, 12000, 560, 10240)
                for (dark in listOf(false, true)) render("request-metrics-${if (dark) "dark" else "light"}", 420, 640) {
                    KinuvoTheme(dark = dark) {
                        Column(Modifier.fillMaxSize().background(color(backgroundColor)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            ChatStatisticsContent(usage, listOf(
                                metrics,
                                metrics.copy(id = "m2", kind = kinuvo.protocol.usage.RequestKind.Reflection, cachedTokens = 0),
                                metrics.copy(id = "m3", kind = kinuvo.protocol.usage.RequestKind.Compaction, inputTokens = null, outputTokens = null, cachedTokens = null, success = false),
                            ))
                        }
                    }
                }
                render("statistics-empty", 390, 400) {
                    KinuvoTheme(dark = false) { ChatStatisticsContent(null, emptyList()) }
                }
                render("statistics-menu", 420, 640) { KinuvoTheme(dark = false) { ChatStatisticsContent(usage, listOf(metrics)) } }
            }
        }
    }
}
