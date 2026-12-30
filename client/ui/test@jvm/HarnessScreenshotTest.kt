package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.agent.*
import kinuvo.app.settings.*
import kinuvo.app.onboarding.*
import kinuvo.ui.agent.*
import kinuvo.ui.settings.*
import kinuvo.ui.onboarding.*
import kinuvo.app.navigation.*
import kinuvo.app.session.*
import kinuvo.ui.session.*

import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.use
import kotlinx.coroutines.Dispatchers
import kinuvo.client.ConnectionState
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kinuvo.ui.design.KinuvoTheme
import kotlinx.serialization.json.Json
import org.jetbrains.skia.EncodedImageFormat
import java.io.File

/** ACP Agent setup and Sessions, rendered to `build/screens/harness-*.png`. */
private class HarnessScreenshotTestFixture {
    val out = File("build/screens").apply { mkdirs() }
    val server = "Mac mini"
    val capabilities = ServerCapabilities("mac", integrations = mapOf("Harness" to setOf("acp", "claude-code", "codex", "remote"), "Exec" to setOf("host"), "Mcp" to setOf("stdio", "http")))
    val claude = HarnessConnectionStatus(HarnessConnection("claude", "Claude Code", ExecutionConnection.ClaudeCode()), ExecutionReadiness(true, true))
    val codex = HarnessConnectionStatus(HarnessConnection("codex", "Codex", ExecutionConnection.Codex()),
        ExecutionReadiness(true, false, "Not signed in", "needs_sign_in"))
    val gemini = HarnessConnectionStatus(HarnessConnection("gemini", "Gemini CLI", ExecutionConnection.Acp(listOf("gemini", "--experimental-acp"))),
        ExecutionReadiness(true, false, "No such file", "not_found"))
    val studio = HarnessConnectionStatus(HarnessConnection("studio", "Studio", ExecutionConnection.Remote("studio"), "Studio"),
        ExecutionReadiness(true, false, "Remote Server unavailable", "host_offline"))
    val kinuvo = AgentInfo(AgentId("main"), "Kinuvo", "host")
    val reviewer = AgentInfo(AgentId("reviewer"), "Reviewer", "external", "Coral Bloom", ExecutionKind.Codex, "codex", server, codex.readiness)
    val builder = AgentInfo(AgentId("builder"), "Builder", "external", "Sky Peak", ExecutionKind.ClaudeCode, "claude", server, claude.readiness)
    val agents = listOf(kinuvo, builder, reviewer)
    val catalog = ExecutionCatalog(listOf(claude, codex, gemini, studio), listOf(
        AgentRegistration(AgentId("milo"), "Milo", "studio", remoteAgentId = "milo"),
        AgentRegistration(AgentId("builder"), "Builder", "claude", cwd = "/Users/fer/dev/kinuvo"), AgentRegistration(AgentId("reviewer"), "Reviewer", "codex", cwd = "/Users/fer/dev/kinuvo")))
    val harnesses = HarnessesState(catalog)

    fun settings(route: Route.Settings, acp: AcpForm? = null, native: NativeForm? = null) =
        SettingsUi(SettingsState(route, harnesses = harnesses, acp = acp, native = native), agents, capabilities = capabilities, serverName = server)

    fun details(agent: AgentInfo) = AgentDetails(agent, AgentSettings("", "", "", "external"), "", "", managed = true, cwd = "/Users/fer/dev/kinuvo")

    @Composable
    fun theme(touch: Boolean = false, content: @Composable () -> Unit) = KinuvoTheme(dark = false) {
        if (touch) androidx.compose.runtime.CompositionLocalProvider(com.composables.ui.theme.LocalInteractionMode provides com.composables.ui.theme.InteractionMode.Touch, content = content)
        else content()
    }

    fun render(name: String, width: Int, height: Int, content: @Composable () -> Unit) = javax.swing.SwingUtilities.invokeAndWait {
        ImageComposeScene(width * 2, height * 2, Density(2f), coroutineContext = Dispatchers.Main, content = content).use { scene ->
            repeat(5) { scene.render(it * 500_000_000L) }
            File(out, "$name.png").writeBytes(scene.render(3_000_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        }
    }
}

val HarnessScreenshotGallery by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { HarnessScreenshotTestFixture() } asContextForEach {

        test("render settings") {
            with(it) {
                render("harness-settings-list-desktop", 1200, 760) { theme { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses)), SettingsActions()) } }
                render("harness-settings-list-phone", 390, 900) { theme(touch = true) { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses)), SettingsActions(), sidebar = false) } }
                val claudeForm = NativeForm.new(ExecutionKind.ClaudeCode, catalog.connections)
                val claudeReady = claudeForm.copy(probed = claudeForm.target, probe = ExecutionProbe(ExecutionReadiness(true, true), "Claude Code", "2.1.357", true, models = listOf(
                    HarnessModel("opus", "Opus 5.6", "For complex work and everyday tasks", default = true), HarnessModel("sonnet", "Sonnet 5.6", "Most efficient for simpler tasks"),
                    HarnessModel("haiku", "Haiku 5.5", "Fastest for quick answers"), HarnessModel("claude-opus-5-5", "Opus 5.5", "For complex work", older = true), HarnessModel("claude-sonnet-5-5", "Sonnet 5.5", older = true))))
                val codexForm = NativeForm.new(ExecutionKind.Codex, catalog.connections)
                val lost = codexForm.copy(probed = codexForm.target, probe = ExecutionProbe(ExecutionReadiness(true, false, "Codex could not be started", "not_found")))
                for ((name, form) in listOf("checking" to claudeForm.copy(checking = true), "ready" to claudeReady, "picked" to claudeReady.copy(model = "sonnet"), "lost" to lost))
                    render("harness-settings-native-$name-phone", 390, 980) {
                        theme(touch = true) { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses, if (form.kind == ExecutionKind.Codex) CodexItem else ClaudeCodeItem, editing = true), native = form), SettingsActions(), sidebar = false) }
                    }
                render("harness-settings-native-ready-desktop", 1200, 900) { theme { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses, ClaudeCodeItem, editing = true), native = claudeReady), SettingsActions()) } }
                render("harness-settings-detail-phone", 390, 844) {
                    theme { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses, "codex")), SettingsActions(), sidebar = false) }
                }
                val form = AcpForm(name = "Gemini CLI", command = "gemini", args = listOf("--experimental-acp"), environment = listOf("GOOGLE_CLOUD_PROJECT" to "work"))
                val probed = form.copy(probe = ExecutionProbe(ExecutionReadiness(true, false, "Not signed in", "needs_sign_in"), "Gemini CLI", "0.9.2", authenticated = false,
                    Json.parseToJsonElement("""[{"id":"chatgpt","name":"ChatGPT account"},{"id":"api","name":"API key"}]""")), probed = form.acp)
                render("harness-settings-acp-form-phone", 390, 844) {
                    theme { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses, editing = true), probed), SettingsActions(), sidebar = false) }
                }
                render("harness-settings-acp-form-unchecked-phone", 390, 700) {
                    theme { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses, editing = true), AcpForm(name = "Gemini", command = "gemini --acp")), SettingsActions(), sidebar = false) }
                }
                render("harness-settings-link-phone", 390, 760) {
                    theme { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses, LinkItem, editing = true)).let {
                        it.copy(state = it.state.copy(link = LinkForm("Studio", "https://studio.example.com", "4f1c…")))
                    }, SettingsActions(), sidebar = false) }
                }
                render("harness-settings-share-phone", 390, 760) {
                    theme { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses, ShareItem, editing = true)).let {
                        it.copy(state = it.state.copy(share = ShareForm("Studio", setOf(AgentId("main"), AgentId("builder"))), grants = listOf(ExposureGrant("laptop", setOf(AgentId("main"))))))
                    }, SettingsActions(), sidebar = false) }
                }
                render("harness-settings-share-code-phone", 390, 760) {
                    theme { SettingsContent(settings(Route.Settings(AgentId("main"), SettingsSection.Harnesses, ShareItem, editing = true)).let {
                        it.copy(state = it.state.copy(share = ShareForm("Studio", setOf(AgentId("main"), AgentId("builder")), "0f9c2e7a1b4d4e8f9a6b3c2d1e0f9a8b7c6d5e4f", "studio"), grants = listOf(ExposureGrant("studio", setOf(AgentId("main"), AgentId("builder"))))))
                    }, SettingsActions(), sidebar = false) }
                }
            }
        }

        test("render new agent") {
            with(it) {
                val start = OnboardingState(step = HarnessStep, steps = agentSteps(HarnessChoice.Kinuvo), agentName = "Wren", avatar = 3, connections = catalog.connections, server = server)
                val choose: @Composable (OnboardingState, Boolean) -> Unit = { s, acp -> HarnessChoices(s, acp, acp, agents, {}, acp, acp) {} }
                render("harness-new-agent-where-390", 390, 900) { theme { OnboardingContent(start, onClose = {}, harness = { choose(start, true) }) } }
                val loading = start.copy(connections = null)
                render("harness-new-agent-where-loading-390", 390, 844) { theme { OnboardingContent(loading, onClose = {}, harness = { choose(loading, true) }) } }
                val picked = start.choose(HarnessChoice.Acp("claude"))
                render("harness-new-agent-where-picked-1100", 1100, 850) { theme { OnboardingContent(picked, onClose = {}, harness = { choose(picked, true) }) } }
                val phone = start.copy(server = "this device", connections = emptyList())
                render("harness-new-agent-where-embedded-390", 390, 844) { theme { OnboardingContent(phone, onClose = {}, harness = { choose(phone, false) }) } }
                val remote = start.choose(HarnessChoice.Remote("studio")).copy(step = PickStep, registrations = catalog.agents,
                    shared = listOf(AgentInfo(AgentId("ada"), "Ada", "host", "Mint Pill"), AgentInfo(AgentId("research"), "Kinuvo", "host", "Honey Star"), AgentInfo(AgentId("milo"), "Milo", "host", "Berry Orb")),
                    picked = setOf(AgentId("ada")))
                render("harness-new-agent-pick-remote-390", 390, 844) {
                    theme { OnboardingContent(remote, action = OnboardingAction("Add 1 Agent"), onClose = {}, pick = { PickAgents(remote) {} }) }
                }
                val identity = picked.copy(step = 4, cwd = "/Users/fer/dev/kinuvo")
                render("harness-new-agent-acp-identity-390", 390, 844) {
                    theme { OnboardingContent(identity, action = OnboardingAction("Meet Wren"), onClose = {}) }
                }
                render("harness-new-agent-acp-identity-invalid-390", 390, 844) {
                    theme { OnboardingContent(identity.copy(cwd = "dev/kinuvo"), action = OnboardingAction("Meet Wren", false), onClose = {}) }
                }
            }
        }

        test("render inspector") {
            with(it) {
                val details = details(reviewer)
                val state = InspectorState(AgentId("reviewer"), details = details, draft = AgentDraft.of(details).copy(cwd = "/Users/fer/dev/other"), connection = codex)
                val host = InspectorHost(agents, capabilities, server)
                render("harness-inspector-acp", 368, 900) { theme { AgentInspectorContent(state, host, InspectorActions(), sheet = false) } }
                render("harness-inspector-acp-sheet-phone", 390, 844) { theme(touch = true) { AgentInspectorContent(state, host, InspectorActions(), sheet = true) } }
            }
        }
    }
}
