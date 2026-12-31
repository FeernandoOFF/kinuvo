package kinuvo.ui.e2e

import kinuvo.app.diagnostics.LogSharing
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import com.composables.ui.theme.InteractionMode
import kinuvo.app.connection.Device
import kinuvo.app.connection.EmbeddedServer
import kinuvo.app.connection.Endpoint
import kinuvo.app.connection.DeviceCredentials
import kinuvo.app.connection.Preferences
import kinuvo.app.connection.Server
import kinuvo.app.connection.Servers
import kinuvo.app.session.AiConsent
import kinuvo.harness.Agent
import kinuvo.server.plugin.ServerPlugin
import kinuvo.testing.server.FakeHarness
import kinuvo.testing.server.Scenario
import kinuvo.testing.server.TestServer
import kinuvo.testing.harness.ModelScript
import kinuvo.client.SdkTransport
import kinuvo.protocol.RequestType
import kinuvo.ui.KinuvoApp
import kinuvo.ui.artifacts.LocalNativeViews
import kinuvo.ui.design.LocalBackdropBlur
import kinuvo.ui.design.LocalForcedDarkTheme
import kinuvo.ui.design.LocalForcedInteractionMode
import kinuvo.ui.kinuvoApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.koin.compose.KoinIsolatedContext
import org.koin.dsl.module
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private const val TIMEOUT = 15_000L

/** Address the pairing screen offers, as on a device; the Server is reached in-process whatever it says. */
private const val SERVER_URL = "http://127.0.0.1:18081"

/**
 * Runs the whole app on a phone-sized touch layout against a real in-process [TestServer], like a Maestro flow: fresh
 * in-memory preferences and credentials, onboarding skipped, pairing with the Server's code. The Server starts with the
 * Agent "E2E Agent" (id `e2e`) and what [scenario] adds; the model answers [REPLY] unless [script] says otherwise,
 * [plugins] add what the Server can do beyond its built-ins and [harnesses] are the external harnesses it can run Agents
 * on. Screenshots go to `build/screens/flows/<flow>/`.
 */
@OptIn(ExperimentalTestApi::class)
internal fun appTest(
    flow: String,
    plugins: List<ServerPlugin> = emptyList(),
    harnesses: List<FakeHarness> = emptyList(),
    script: ModelScript.() -> Unit = {},
    scenario: suspend Scenario.(Agent) -> Unit = {},
    /** A desktop window with a pointer, instead of a phone. */
    desktop: Boolean = false,
    /** Forces the dark palette, regardless of the host's own appearance; screenshots default to the light one. */
    dark: Boolean = false,
    onboarding: Boolean = false,
    /** Delays every streamed frame of the model's reply, to widen a run's live window. */
    modelDelayMillis: Long = 0,
    logSharing: LogSharing? = null,
    /** Starts already paired with the Server, as an app reopened after pairing. */
    paired: Boolean = false,
    /** Starts with a saved Server dropped for its old WebSocket address. */
    pairingRequired: Boolean = false,
    /** Asks before messages first go to a third-party provider, as phones do. */
    aiConsent: Boolean = false,
    block: suspend AppTest.() -> Unit,
) = (if (desktop) ::runDesktopTest else ::runPhoneTest) {
    val server = withContext(Dispatchers.Default) {
        TestServer.start(plugins = plugins, harnesses = harnesses, script = { reply(REPLY); script() }, modelDelayMillis = modelDelayMillis, scenario = {
            val agent = agent("e2e", "E2E Agent")
            withoutDefaultAgent()
            scenario(agent)
        })
    }
    val saved = if (paired) withContext(Dispatchers.Default) { server.pairDevice() } else null
    try {
        runApp({ server.transport() }, AppTest(this, server, flow), block, if (desktop) InteractionMode.Pointer else InteractionMode.Touch, dark = dark,
            embedded = if (onboarding) object : EmbeddedServer {
                private var token: String? = null
                override suspend fun endpoint() = Endpoint("local://test-server", token ?: server.pairDevice().also { token = it }, transport = { server.transport() })
            } else null, logSharing = logSharing,
            preferences = if (pairingRequired) mapOf("pairingRequired" to "true") else emptyMap(), aiConsent = aiConsent,
            prepare = { servers -> saved?.let { servers.select(servers.remember(Server.Remote(SERVER_URL), it)) } })
    } finally {
        withContext(Dispatchers.Default + NonCancellable) { server.stop() }
    }
}

/** What the scripted model answers unless a test scripts more. */
internal const val REPLY = "Hello from the scripted model"

@OptIn(ExperimentalTestApi::class)
private suspend fun <T : AppDriver> ComposeUiTest.runApp(connect: (String) -> SdkTransport, app: T, block: suspend T.() -> Unit, mode: InteractionMode = InteractionMode.Touch, dark: Boolean = false, embedded: EmbeddedServer? = null, logSharing: LogSharing? = null,
    preferences: Map<String, String> = emptyMap(), aiConsent: Boolean = false, prepare: (Servers) -> Unit = {}) {
    val values = preferences.toMutableMap()
    val tokens = mutableMapOf<String, String>()
    val stored = object : Preferences {
        override fun get(key: String) = values[key]
        override fun set(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
        override fun clear() = values.clear()
    }
    val credentials = object : DeviceCredentials {
        override fun read(server: String) = tokens[server]
        override fun write(server: String, token: String) { tokens[server] = token }
        override fun delete(server: String) { tokens.remove(server) }
    }
    val koin = kinuvoApplication(module {
        // Never this machine's own logs and crashes.
        single<LogSharing> { logSharing ?: object : LogSharing {
            override fun crashedLastTime() = false
            override fun dismissCrash() {}
            override suspend fun bundle(): String = error("No logs in tests")
        } }
        single<Preferences> { stored }
        single { AiConsent(get(), aiConsent) }
        single<DeviceCredentials> { credentials }
        single { Device("Test phone", "UTC", SERVER_URL) }
        single { Servers(get(), embedded, get(), sdkTransport = connect).apply { onboardingComplete = embedded == null } }
    })
    prepare(koin.koin.get())
    mainClock.autoAdvance = false
    try {
        setContent {
            CompositionLocalProvider(
                LocalViewModelStoreOwner provides app.viewModels,
                LocalLifecycleOwner provides app,
                LocalForcedInteractionMode provides mode,
                LocalForcedDarkTheme provides dark,
                LocalBackdropBlur provides false,
                LocalNativeViews provides false,
            ) {
                KoinIsolatedContext(koin) { KinuvoApp() }
            }
        }
        app.settle()
        app.block()
    } finally {
        app.viewModels.viewModelStore.clear()
        koin.close()
    }
}

@OptIn(ExperimentalTestApi::class)
internal abstract class AppDriver(val ui: ComposeUiTest, private val flow: String) : LifecycleOwner {
    /** What the pairing screen takes. */
    abstract val pairingCode: String

    /** What the Agent answers to the first message of [startChat]. */
    abstract val reply: String

    /** What the Session [startChat] opens is called in the Sessions list. */
    abstract val sessionTitle: String

    /** What a timed-out wait adds to its failure, e.g. what the Server saw. */
    protected abstract fun diagnostics(): String

    override val lifecycle = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.RESUMED }
    val viewModels = object : ViewModelStoreOwner { override val viewModelStore = ViewModelStore() }
    private var shots = 0

    /** Matches what Maestro's text selectors see: a node's text, content description or field text, as a case-insensitive full regex. */
    fun label(text: String): SemanticsMatcher {
        val regex = Regex(text, RegexOption.IGNORE_CASE)
        return SemanticsMatcher("label ~ $text") { node ->
            val config = node.config
            (config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                listOfNotNull(config.getOrNull(SemanticsProperties.EditableText)?.text)).any { regex.matches(it) }
        }
    }

    private fun shown(matcher: SemanticsMatcher, unmerged: Boolean = false): List<SemanticsNodeInteraction> {
        val all = ui.onAllNodes(matcher, useUnmergedTree = unmerged)
        return List(all.fetchSemanticsNodes().size) { all[it] }.filter { runCatching { it.assertIsDisplayed() }.isSuccess }
    }

    /**
     * Lets the app run: the screen keeps perpetual animations, so the test clock is advanced by hand while Server work
     * runs in real time.
     */
    suspend fun settle(millis: Long = 600) {
        ui.mainClock.advanceTimeBy(millis)
        ui.waitForIdle()
    }

    suspend fun until(description: String, timeout: Long = TIMEOUT, condition: () -> Boolean) {
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            settle(100)
            if (condition()) return
            if (start.elapsedNow().inWholeMilliseconds > timeout) {
                runCatching { ui.saveScreenshot("$flow/failure") }
                throw AssertionError("Timed out waiting for $description; ${diagnostics()}\n" +
                    ui.onRoot().printToString(Int.MAX_VALUE))
            }
            withContext(Dispatchers.Default) { delay(20) }
        }
    }

    fun visible(text: String) = shown(label(text)).isNotEmpty()

    suspend fun await(text: String, timeout: Long = TIMEOUT) = await(label(text), timeout)

    suspend fun await(matcher: SemanticsMatcher, timeout: Long = TIMEOUT): SemanticsNodeInteraction {
        until("${matcher.description} to be shown", timeout) { shown(matcher).isNotEmpty() }
        return shown(matcher).first()
    }

    suspend fun gone(text: String, timeout: Long = TIMEOUT) = until("$text to disappear", timeout) { !visible(text) }

    suspend fun tap(text: String) = tap(label(text))

    /** Lets any screen transition finish first; taps on a screen still sliding in are dropped, as on a device. */
    suspend fun tap(matcher: SemanticsMatcher) { await(matcher); settle(); await(matcher).performClick(); settle() }

    /** Taps the [text] node nearest above [anchor], like Maestro's `above:` selector. */
    suspend fun tapAbove(text: String, anchor: String) = tapNear(text, anchor, above = true)

    /** Taps the [text] node nearest below [anchor], like Maestro's `below:` selector. */
    suspend fun tapBelow(text: String, anchor: String) = tapNear(text, anchor, above = false)

    /** Uses the unmerged tree, since a container merging its descendants would otherwise stand in for [anchor]. */
    private suspend fun tapNear(text: String, anchor: String, above: Boolean) {
        until("$anchor to be shown") { shown(label(anchor), unmerged = true).isNotEmpty() }
        val bounds = shown(label(anchor), unmerged = true).first().fetchSemanticsNode().boundsInRoot
        fun candidates() = shown(label(text), unmerged = true).map { it to it.fetchSemanticsNode().boundsInRoot }
            .filter { (_, it) -> if (above) it.center.y < bounds.center.y else it.center.y > bounds.center.y }
        until("$text ${if (above) "above" else "below"} $anchor") { candidates().isNotEmpty() }
        candidates().minBy { (_, it) -> kotlin.math.abs(it.center.y - bounds.center.y) }.first.performClick()
        settle()
    }

    /** Swipes across the screen between points given in percent, like Maestro's `swipe`. */
    suspend fun swipe(fromX: Int, fromY: Int, toX: Int, toY: Int) {
        ui.onRoot().performTouchInput {
            swipe(Offset(width * fromX / 100f, height * fromY / 100f), Offset(width * toX / 100f, height * toY / 100f), 300)
        }
        settle()
    }

    /** Types into the focused field, like Maestro's `inputText`. */
    suspend fun type(text: String) { ui.onNode(isFocused()).performTextInput(text); settle() }

    suspend fun clear() { ui.onNode(isFocused()).performTextClearance(); settle() }

    /**
     * Brings [text] on screen like Maestro's `scrollUntilVisible`: lazy lists scroll to it directly, other containers are
     * swiped (animated scrolls never finish while the clock is held).
     */
    suspend fun scrollTo(text: String, up: Boolean = false) {
        repeat(12) {
            if (visible(text)) return settle()
            val lazy = ui.onAllNodes(hasScrollToNodeAction())
            val scrolled = List(lazy.fetchSemanticsNodes().size) { lazy[it] }.any { runCatching { it.performScrollToNode(label(text)) }.isSuccess }
            if (!scrolled) swipe(50, if (up) 35 else 70, 50, if (up) 70 else 35) else settle()
        }
        await(text, 1_000)
    }

    suspend fun background() { ui.runOnUiThread { lifecycle.currentState = Lifecycle.State.CREATED }; settle() }

    suspend fun foreground() { ui.runOnUiThread { lifecycle.currentState = Lifecycle.State.RESUMED }; settle() }

    suspend fun screenshot(name: String) {
        settle()
        ui.saveScreenshot("$flow/${(++shots).toString().padStart(2, '0')}-$name")
    }

    /** Like [screenshot], but checked against a committed golden instead of only saved. */
    suspend fun assertScreenshot(name: String) {
        settle()
        ui.assertScreenshot("$flow/${(++shots).toString().padStart(2, '0')}-$name")
    }
}

@OptIn(ExperimentalTestApi::class)
internal class AppTest(ui: ComposeUiTest, val server: TestServer, flow: String) : AppDriver(ui, flow) {
    override val pairingCode get() = server.pairingCode
    override val reply = REPLY
    override val sessionTitle = "Hello from Maestro"

    override fun diagnostics() = "requests seen: ${server.spy.methods}"

    /** Asserts the Server got exactly [count] requests of [method], waiting briefly for in-flight ones. */
    suspend fun requests(method: RequestType<*, *>, count: Int) {
        runCatching { until("${method.name} x$count", 3_000) { server.spy.count(method) == count } }
        assertEquals(count, server.spy.count(method), "requests of ${method.name}; ${diagnostics()}")
    }

    suspend fun requestsPerStream(method: RequestType<*, *>) {
        requestsAtLeast(method)
        val requests = server.spy.requests.filter { it.method == method.name }
        assertTrue(requests.all { it.stream != null }, "${method.name} must bind to a stream")
        assertEquals(requests.size, requests.map { it.stream }.distinct().size, "one ${method.name} per stream")
    }

    suspend fun requestsAtLeast(method: RequestType<*, *>, count: Int = 1) {
        runCatching { until("${method.name} x$count+", 3_000) { server.spy.count(method) >= count } }
        assertTrue(server.spy.count(method) >= count, "requests of ${method.name}: ${server.spy.count(method)} < $count; ${diagnostics()}")
    }
}
