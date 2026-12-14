package kinuvo.server

import arrow.core.raise.context.either
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.browser.*
import kinuvo.protocol.screen.*
import kinuvo.server.plugin.BrowserService
import kinuvo.server.plugin.ScreenGate
import kinuvo.server.plugin.ScreenSource
import kinuvo.server.screens.*
import kinuvo.testing.testClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.coroutines.CoroutineContext
import kotlin.test.*

private val owner = BrowserOwner(AgentId("test"))

private class FakeBrowser : BrowserService {
    val opening = ScreenGate()
    val gates = mutableMapOf<String, ScreenGate>()
    val tabs = mutableListOf<BrowserTab>()
    val commands = mutableListOf<BrowserCommand>()
    var failing: ((BrowserCommand) -> Unit)? = null
    override fun openingGate(owner: BrowserOwner) = opening
    override suspend fun gate(owner: BrowserOwner, tabId: String) = gates.getOrPut(tabId) { ScreenGate() }
    override suspend fun owners() = listOf(owner)
    override suspend fun tabs(owner: BrowserOwner) = tabs.toList()
    override suspend fun command(command: BrowserCommand, user: Boolean): BrowserFrame? = null
    override suspend fun userCommand(command: BrowserCommand): BrowserFrame? {
        failing?.invoke(command)
        commands += command
        if (command.action != BrowserAction.Open) return null
        val tab = BrowserTab("tab${tabs.size + 1}", owner.agentId, "Page", "about:blank").also { tabs += it }
        return BrowserFrame(tab, "r")
    }
    override fun screen(owner: BrowserOwner, tabId: String) = object : ScreenSource {
        override val ref = ScreenRef("browser", tabId, owner)
        override val capabilities = ScreenCapabilities(ScreenDelivery.Continuous, setOf("tap", "type", "key"), resize = true)
        override fun frames(thumbnail: Boolean): Flow<ScreenSample> = flow { emit(ScreenSample("image", 10, 10, "10x10")); awaitCancellation() }
    }
}

private class Ready(val tab: ScreenInfo, val subscription: String, val ack: ScreenFrameAck) {
    fun input(sequence: Long, vararg actions: ScreenAction, generation: Long = tab.control.generation) =
        ScreenInputRequest(subscription, ScreenInput(ack, "10x10", generation, sequence, actions.toList()))
}

private class Replays(context: CoroutineContext, val frames: Channel<ScreenFrame>) {
    private val job = Job()
    private val scope = CoroutineScope(context + job)
    private val budget = ScreenBudget()
    private val connections = mutableListOf<Screens>()
    val browser = FakeBrowser()
    private val fixture = RuntimeFixture()
    private val computers = Computers(SessionLog(fixture.store, clock = testClock), { Broker() }, testClock, fixture.sources.dispatchers.default)
    fun connect() = Screens(computers, { browser }, {}, scope, { "phone" }, budget, { frames.trySend(it) }, {}).also { connections += it }
    fun gatewayCaller(stream: String?) = GatewayClients(object : GatewayHost by RecordingHost() {
        override fun screens(scope: CoroutineScope, device: () -> String, emit: (ScreenFrame) -> Unit, status: (ScreenStreamStatus) -> Unit, watchable: Boolean) =
            Screens(computers, { browser }, {}, scope, device, budget, emit, status, watchable)
    }, scope, { 0L }, ids()).caller(phone, setOf(Capability.Management), stream)
    val screens = connect()
    suspend fun close() { connections.forEach { it.close("phone") }; job.cancelAndJoin() }
    suspend fun ready(): Ready {
        val tab = open()
        val subscription = assertNotNull(raised { screens.watch(ScreenWatch(tab.ref)) }.getOrNull())
        val frame = frames.receive()
        val ack = ScreenFrameAck(frame.subscription, frame.epoch, frame.sequence)
        assertTrue(raised { screens.ack(ack) }.isRight())
        return Ready(tab, subscription.id, ack)
    }
    suspend fun <A> raised(block: suspend context(arrow.core.raise.Raise<ScreenError>) () -> A) = either<ScreenError, A> { block() }
    suspend fun open(): ScreenInfo = assertNotNull(raised { screens.open("phone", ScreenOpen(owner)) }.getOrNull())
}

val ScreensReplayTest by testSuite(testConfig = TestConfig.testScope(true)) {
    testFixture { Replays(currentCoroutineContext(), Channel(Channel.UNLIMITED)) } closeWith { close() } asContextForEach {
        test("a resent open opens another tab") {
            with(it) {
                val first = open()
                val second = open()
                assertNotEquals(first.ref, second.ref)
                assertEquals(2, browser.commands.count { c -> c.action == BrowserAction.Open })
            }
        }

        test("a streamless or unknown gateway stream opens no tab") {
            with(it) {
                listOf(null, "unknown").forEach { stream ->
                    val caller = gatewayCaller(stream)
                    repeat(2) { assertIs<ScreenError.Conflict>(raised { caller.screens.open("phone", ScreenOpen(owner)) }.leftOrNull()) }
                }
                assertTrue(browser.commands.none { c -> c.action == BrowserAction.Open })
                assertTrue(browser.tabs.isEmpty())
            }
        }

        test("a resent command repeats its effect") {
            with(it) {
                val tab = open()
                val navigate = ScreenCommand(tab.ref, tab.control.generation, ScreenCommandKind.Navigate, "https://example.test")
                repeat(2) { assertTrue(raised { screens.command("phone", navigate) }.isRight()) }
                assertEquals(2, browser.commands.count { c -> c.action == BrowserAction.Navigate })
            }
        }

        test("a resent watch starts another subscription") {
            with(it) {
                val tab = open()
                val ids = List(2) { assertNotNull(raised { screens.watch(ScreenWatch(tab.ref)) }.getOrNull()).id }
                assertEquals(2, ids.toSet().size)
            }
        }

        test("a resent control, ack and input are refused after the first landed") {
            with(it) {
                val tab = open()
                val held = tab.control
                val release = ScreenControlRequest(tab.ref, held.generation, false)
                assertTrue(raised { screens.control("phone", release) }.isRight())
                assertEquals(ScreenError.Conflict("Screen control changed"), raised { screens.control("phone", release) }.leftOrNull())
                val retaken = assertNotNull(raised { screens.control("phone", ScreenControlRequest(tab.ref, held.generation + 1, true)) }.getOrNull())
                val subscription = assertNotNull(raised { screens.watch(ScreenWatch(tab.ref)) }.getOrNull())
                val frame = frames.receive()
                val ack = ScreenFrameAck(frame.subscription, frame.epoch, frame.sequence)
                val acked = raised { screens.ack(ack) }
                assertTrue(acked.isRight(), acked.toString())
                assertEquals(ScreenError.Conflict("Unknown frame acknowledgement"), raised { screens.ack(ack) }.leftOrNull())
                val input = ScreenInputRequest(subscription.id, ScreenInput(ack, "10x10", retaken.generation, 0, listOf(ScreenAction(ScreenActionKind.Tap, 1, 1))))
                assertEquals(1, assertNotNull(raised { screens.input("phone", input) }.getOrNull()).applied)
                assertFailsWith<IllegalArgumentException> { raised { screens.input("phone", input) } }
                assertEquals(1, browser.commands.count { c -> c.action == BrowserAction.Click })
            }
        }

        test("the subscription cap is a conflict, shared across connections, and frees with each release") {
            with(it) {
                val tab = open()
                val ids = List(4) { assertNotNull(raised { screens.watch(ScreenWatch(tab.ref)) }.getOrNull()).id }
                val other = connect()
                val refused = raised { other.watch(ScreenWatch(tab.ref)) }.leftOrNull()
                assertEquals(ScreenError.Conflict("Too many Screen subscriptions for this Device"), refused)
                assertEquals(ScreenError.Conflict("Too many Screen subscriptions"), raised { screens.watch(ScreenWatch(tab.ref)) }.leftOrNull())
                screens.unwatch(ids.first())
                assertTrue(raised { other.watch(ScreenWatch(tab.ref)) }.isRight())
            }
        }

        test("input stops before applying anything on a stale control or an out of range action") {
            with(it) {
                val ready = ready()
                val tap = ScreenAction(ScreenActionKind.Tap, 1, 1)
                assertIs<ScreenError.Conflict>(raised { screens.input("phone", ready.input(0, tap, generation = 99)) }.leftOrNull())
                assertFailsWith<IllegalArgumentException> { raised { screens.input("phone", ready.input(0, tap, ScreenAction(ScreenActionKind.Tap, 50, 1))) } }
                assertEquals(0, browser.commands.count { c -> c.action == BrowserAction.Click })
            }
        }

        test("a backend failure before any action landed is an error, after one a partial outcome") {
            with(it) {
                val ready = ready()
                val tap = ScreenAction(ScreenActionKind.Tap, 1, 1)
                browser.failing = { error("Computer disconnected") }
                assertFailsWith<ScreenInputFailed> { raised { screens.input("phone", ready.input(0, tap)) } }
                var clicks = 0
                browser.failing = { if (++clicks == 2) error("Computer disconnected") }
                val partial = assertNotNull(raised { screens.input("phone", ready.input(1, tap, tap, tap)) }.getOrNull())
                assertEquals(1, partial.applied)
                assertNotNull(partial.message)
            }
        }

        test("an oversized text or unknown key rejects the whole batch before any action runs") {
            with(it) {
                val ready = ready()
                val tap = ScreenAction(ScreenActionKind.Tap, 1, 1)
                val long = ScreenAction(ScreenActionKind.Type, text = "a".repeat(BrowserTextLimit + 1))
                assertIs<ScreenError.Invalid>(raised { screens.input("phone", ready.input(0, tap, long)) }.leftOrNull())
                assertIs<ScreenError.Invalid>(raised { screens.input("phone", ready.input(0, tap, ScreenAction(ScreenActionKind.Key, key = "F13"))) }.leftOrNull())
                assertIs<ScreenError.Invalid>(raised { screens.input("phone", ready.input(0, ScreenAction(ScreenActionKind.Tap))) }.leftOrNull())
                assertTrue(browser.commands.none { c -> c.action != BrowserAction.Open })
            }
        }

        test("an untyped backend failure on the first action is internal, never invalid params") {
            with(it) {
                val ready = ready()
                browser.failing = { throw IllegalArgumentException("Backend detail") }
                assertFailsWith<ScreenInputFailed> { raised { screens.input("phone", ready.input(0, ScreenAction(ScreenActionKind.Tap, 1, 1))) } }
            }
        }

        test("control lost mid-batch stops the remaining actions and reports what ran") {
            with(it) {
                val ready = ready()
                val tap = ScreenAction(ScreenActionKind.Tap, 1, 1)
                browser.failing = { browser.gates.getValue(ready.tab.ref.id).disconnect("phone") }
                val result = assertNotNull(raised { screens.input("phone", ready.input(0, tap, tap, tap)) }.getOrNull())
                assertEquals(1, result.applied)
                assertNotNull(result.message)
                assertEquals(1, browser.commands.count { c -> c.action == BrowserAction.Click })
            }
        }
    }
}
