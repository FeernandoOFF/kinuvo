package kinuvo.server

import arrow.core.raise.context.either
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.browser.*
import kinuvo.protocol.screen.*
import kinuvo.server.plugin.BrowserService
import kinuvo.server.plugin.ScreenGate
import kinuvo.server.plugin.ScreenSource
import kinuvo.server.screens.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.test.*

private val owner = BrowserOwner(AgentId("test"))

private class FakeBrowser : BrowserService {
    val opening = ScreenGate()
    val gates = mutableMapOf<String, ScreenGate>()
    val tabs = mutableListOf<BrowserTab>()
    val commands = mutableListOf<BrowserCommand>()
    override fun openingGate(owner: BrowserOwner) = opening
    override suspend fun gate(owner: BrowserOwner, tabId: String) = gates.getOrPut(tabId) { ScreenGate() }
    override suspend fun owners() = listOf(owner)
    override suspend fun tabs(owner: BrowserOwner) = tabs.toList()
    override suspend fun command(command: BrowserCommand, user: Boolean): BrowserFrame? = null
    override suspend fun userCommand(command: BrowserCommand): BrowserFrame? {
        commands += command
        if (command.action != BrowserAction.Open) return null
        val tab = BrowserTab("tab${tabs.size + 1}", owner.agentId, "Page", "about:blank").also { tabs += it }
        return BrowserFrame(tab, "r")
    }
    override fun screen(owner: BrowserOwner, tabId: String) = object : ScreenSource {
        override val ref = ScreenRef("browser", tabId, owner)
        override val capabilities = ScreenCapabilities(ScreenDelivery.Continuous, setOf("tap"), resize = true)
        override fun frames(thumbnail: Boolean): Flow<ScreenSample> = flow { emit(ScreenSample("image", 10, 10, "10x10")); awaitCancellation() }
    }
}

private class Replays(scope: CoroutineScope, val frames: Channel<ScreenFrame>) {
    val browser = FakeBrowser()
    val screens = Screens(Computers(SessionLog(RuntimeFixture().store)) { Broker() }, { browser }, {}, scope, { "phone" }, ScreenBudget(), { frames.trySend(it) }, {})
    suspend fun <A> raised(block: suspend context(arrow.core.raise.Raise<ScreenError>) () -> A) = either<ScreenError, A> { block() }
    suspend fun open(): ScreenInfo = assertNotNull(raised { screens.open("phone", ScreenOpen(owner)) }.getOrNull())
}

val ScreensReplayTest by testSuite(testConfig = TestConfig.testScope(true)) {
    testFixture { Replays(CoroutineScope(currentCoroutineContext() + Job()), Channel(Channel.UNLIMITED)) } asContextForEach {
        test("a resent open opens another tab") {
            with(it) {
                val first = open()
                val second = open()
                assertNotEquals(first.ref, second.ref)
                assertEquals(2, browser.commands.count { c -> c.action == BrowserAction.Open })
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
    }
}
