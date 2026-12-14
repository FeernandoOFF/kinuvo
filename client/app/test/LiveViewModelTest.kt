@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.app.LiveViewModelTestFixture.Fake

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.screen.*
import kinuvo.client.StreamOpening
import kinuvo.client.StreamReset
import kinuvo.protocol.runtime.StreamOpened
import kinuvo.protocol.browser.*
import kinuvo.protocol.screen.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import androidx.lifecycle.ViewModelStore
import kotlin.test.*

private class LiveViewModelTestFixture {
    val ref = ScreenRef("computer", "one")
    class Fake(val ref: ScreenRef) : ScreensRepository {
        override val connected = MutableStateFlow(false)
        override var retainsWatches = false
        override val openings = MutableSharedFlow<StreamOpening>()
        val acknowledgements = mutableListOf<ScreenFrameAck>()
        val claims = mutableListOf<ScreenControlRequest>()
        override val frames = MutableSharedFlow<ScreenFrame>(extraBufferCapacity = 5)
        override val status = MutableSharedFlow<ScreenStreamStatus>()
        override val changes = MutableSharedFlow<BrowserOwner?>()
        var control = ScreenControl(1, "device")
        var epoch = 0
        var watches = mutableListOf<String>()
        var inputs = mutableListOf<ScreenInputRequest>()
        var inputBlock: CompletableDeferred<Unit>? = null
        var partial = false
        var emitWhileStarting = false
        override suspend fun device() = "device"
        var screens: List<ScreenInfo>? = null
        override suspend fun list(owner: BrowserOwner?) = screens ?: listOf(ScreenInfo(ref, "Phone", ScreenCapabilities(ScreenDelivery.CaptureRefresh, setOf("tap")), ScreenStatus.Ready, control))
        override suspend fun watch(ref: ScreenRef, thumbnail: Boolean): ScreenSubscription {
            val sub = ScreenSubscription("s${++epoch}", "e$epoch")
            watches.add(sub.id)
            if (emitWhileStarting) { frames.emit(frame()); yield() }
            return sub
        }
        override suspend fun unwatch(id: String) { watches.remove(id) }
        override suspend fun ack(frame: ScreenFrameAck) { acknowledgements += frame }
        override suspend fun control(request: ScreenControlRequest): ScreenControl { claims += request; return control }
        override suspend fun input(request: ScreenInputRequest): ScreenInputResult { inputs.add(request); inputBlock?.await(); return ScreenInputResult(if (partial) 0 else request.input.actions.size, if (partial) "Unknown outcome" else null) }
        val opens = mutableListOf<ScreenOpen>()
        override suspend fun open(request: ScreenOpen): ScreenInfo { opens.add(request); return list(null).first() }
        val commands = mutableListOf<ScreenCommand>()
        override suspend fun command(request: ScreenCommand) { commands.add(request) }
        fun frame() = ScreenFrame(ref, "s$epoch", "e$epoch", 1, ScreenSample("image", 100, 100, "geometry"))
    }
    fun run(target: ScreenRef = ref, block: suspend TestScope.(Fake, LiveViewModel) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val fake = Fake(target)
        val vm = LiveViewModel(fake, target.owner)
        val store = ViewModelStore().also { it.put("live", vm) }
        try { runCurrent(); fake.connected.value = true; runCurrent(); block(fake, vm) }
        finally { store.clear(); Dispatchers.resetMain() }
    }
}

val LiveViewModelTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("action errors drop the agent-facing advice") {
        assertEquals("That may not have worked: Element not found", actionError("Browser action failed; outcome may be unknown. Element not found Observe before trying again."))
        assertEquals("That may not have worked. Check the screen before trying again.", actionError("Capture and inspect before continuing."))
        assertEquals("That may not have worked. Check the screen before trying again.", actionError(null))
    }
    test("HTTP owners preserve watches on resume, rebuild on reset and reclaim requested control", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val fake = Fake(ScreenRef("computer", "one")).also { it.retainsWatches = true }
            val vm = LiveViewModel(fake)
            val store = ViewModelStore().also { it.put("live", vm) }
            try {
                runCurrent()
                fake.connected.value = true
                fake.openings.emit(StreamOpening(StreamOpened("s", "e", false), StreamReset.Initial, 1))
                runCurrent()
                vm.takeover(true); runCurrent()
                val subscription = vm.state.value.subscription
                assertNotNull(subscription)
                val first = fake.frame()
                fake.frames.emit(first); runCurrent()
                vm.drawn(first); runCurrent()
                fake.connected.value = false; runCurrent()
                assertFalse(vm.state.value.interactive)
                assertEquals(subscription, vm.state.value.subscription)
                fake.connected.value = true
                fake.openings.emit(StreamOpening(StreamOpened("s", "e", true), StreamReset.Resumed, 2))
                runCurrent()
                fake.frames.emit(first); runCurrent(); vm.drawn(first); runCurrent()
                assertEquals(subscription, vm.state.value.subscription)
                assertEquals(listOf(first.ack()), fake.acknowledgements)
                assertEquals(2, fake.epoch)
                fake.connected.value = false; runCurrent()
                fake.watches.clear()
                fake.connected.value = true
                fake.openings.emit(StreamOpening(StreamOpened("new", "e", false), StreamReset.Lost, 3))
                runCurrent()
                assertNotEquals(subscription, vm.state.value.subscription)
                assertEquals(3, fake.epoch)
                assertEquals(2, fake.claims.size, "the owner asks for control again after re-reading its generation")
                assertTrue(fake.inputs.isEmpty())
            } finally { store.clearAndJoin(); Dispatchers.resetMain() }
        }
    }

    test("HTTP resume acknowledges a frame first drawn while detached once", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val fake = Fake(ScreenRef("computer", "one")).also { it.retainsWatches = true }
            val vm = LiveViewModel(fake)
            val store = ViewModelStore().also { it.put("live", vm) }
            try {
                runCurrent(); fake.connected.value = true
                fake.openings.emit(StreamOpening(StreamOpened("s", "e", false), StreamReset.Initial, 1)); runCurrent()
                val frame = fake.frame()
                fake.frames.emit(frame); runCurrent()
                fake.connected.value = false; runCurrent()
                vm.drawn(frame); runCurrent()
                assertTrue(fake.acknowledgements.isEmpty())
                fake.connected.value = true
                fake.openings.emit(StreamOpening(StreamOpened("s", "e", true), StreamReset.Resumed, 2)); runCurrent()
                vm.drawn(frame); runCurrent()
                assertEquals(listOf(frame.ack()), fake.acknowledgements)
                assertEquals(1, fake.epoch)
            } finally { store.clearAndJoin(); Dispatchers.resetMain() }
        }
    }

    testFixture { LiveViewModelTestFixture() } asContextForEach {
        test("computers exclude browsers and agents stay isolated", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
                    val owner = BrowserOwner(AgentId("agent"))
                    val other = BrowserOwner(AgentId("other-agent"))
                    val first = ScreenRef("browser", "first", owner)
                    val second = ScreenRef("browser", "second", other)
                    val fake = Fake(first)
                    fake.screens = listOf(first, second).map { ScreenInfo(it, it.id, ScreenCapabilities(ScreenDelivery.Continuous, emptySet()), ScreenStatus.Ready) }
                    val global = LiveViewModel(fake)
                    val scoped = LiveViewModel(fake, owner)
                    val store = ViewModelStore().also { it.put("global", global); it.put("scoped", scoped) }
                    try {
                        runCurrent(); fake.connected.value = true; runCurrent()
                        assertEquals(emptyList(), global.state.value.screens.map { it.ref })
                        global.select(second); runCurrent(); assertEquals(null, global.state.value.selected)
                        assertEquals(listOf(first), scoped.state.value.screens.map { it.ref })
                        scoped.select(second); runCurrent(); assertEquals(first, scoped.state.value.selected)
                    } finally { store.clear(); Dispatchers.resetMain() }
                }
            }
        }

        test("only drawn epoch can send and disconnect invalidates immediately") {
            with(it) {
                run { fake, vm ->
                    val frame = fake.frame()
                    fake.frames.emit(frame); runCurrent()
                    assertFalse(vm.state.value.interactive)
                    vm.drawn(frame); runCurrent()
                    assertTrue(vm.state.value.interactive)
                    fake.connected.value = false; runCurrent()
                    assertFalse(vm.state.value.interactive)
                    fake.connected.value = true; runCurrent()
                    fake.frames.emit(frame); vm.drawn(frame); runCurrent()
                    assertNull(vm.state.value.displayed)
                    assertNull(vm.state.value.frame)
                    val next = fake.frame(); fake.frames.emit(next); runCurrent(); vm.drawn(next); runCurrent()
                    assertTrue(vm.state.value.interactive)
                }
            }
        }

        test("history commands require takeover and a fresh draw and are sent once") {
            with(it) {
                run(ScreenRef("browser", "one", BrowserOwner(AgentId("agent")))) { fake, vm ->
                    vm.command(ScreenCommandKind.Back); runCurrent()
                    assertTrue(fake.commands.isEmpty())
                    for (action in listOf(ScreenCommandKind.Back, ScreenCommandKind.Forward)) {
                        val frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                        vm.command(action); vm.command(action); runCurrent()
                        assertEquals(action, fake.commands.last().action)
                        assertEquals(ScreenCommand(fake.ref, fake.control.generation, action), fake.commands.last())
                        assertNull(vm.state.value.displayed)
                    }
                    assertEquals(2, fake.commands.size)
                    fake.control = ScreenControl(2, "other")
                    vm.retry(); runCurrent()
                    val frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                    vm.command(ScreenCommandKind.Back); runCurrent()
                    assertEquals(2, fake.commands.size)
                }
            }
        }

        test("blank open goes to the home page") {
            with(it) {
                run(ScreenRef("browser", "one", BrowserOwner(AgentId("agent")))) { fake, vm ->
                    vm.open(""); runCurrent()
                    assertEquals("https://www.google.com", fake.opens.single().url)
                }
            }
        }

        test("resizing requires local control and does not loop before the new frame") {
            with(it) {
                run { fake, vm ->
                    fake.screens = listOf(ScreenInfo(fake.ref, "Browser", ScreenCapabilities(ScreenDelivery.Continuous, setOf("tap"), resize = true), ScreenStatus.Ready, fake.control))
                    vm.retry(); runCurrent()
                    vm.resize(390, 600); runCurrent()
                    vm.resize(390, 600); runCurrent()
                    assertEquals(listOf(ScreenCommand(fake.ref, 1, ScreenCommandKind.Resize, width = 390, height = 600)), fake.commands)
                    fake.screens = fake.screens!!.map { it.copy(control = ScreenControl(2, "other")) }
                    vm.retry(); runCurrent(); vm.resize(400, 700); runCurrent()
                    assertEquals(1, fake.commands.size)
                }
            }
        }

        test("rapid typing is ordered and queued keys cannot cross control or disconnect") {
            with(it) {
                run { fake, vm ->
                    fake.screens = listOf(ScreenInfo(fake.ref, "Screen", ScreenCapabilities(ScreenDelivery.Continuous, setOf("type", "key")), ScreenStatus.Ready, fake.control))
                    vm.retry(); runCurrent()
                    var frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                    val gate = CompletableDeferred<Unit>(); fake.inputBlock = gate
                    for (text in listOf("a", "b", "日本語")) vm.input(frame, listOf(ScreenAction(ScreenActionKind.Type, text = text)))
                    runCurrent()
                    assertEquals(1, fake.inputs.size)
                    gate.complete(Unit); runCurrent()
                    assertEquals(listOf("a", "b", "日本語"), fake.inputs.map { it.input.actions.single().text })
                    assertEquals(listOf(0L, 1L, 2L), fake.inputs.map { it.input.sequence })
                    val held = CompletableDeferred<Unit>(); fake.inputBlock = held
                    vm.input(frame, listOf(ScreenAction(ScreenActionKind.Key, key = "Backspace"))); runCurrent()
                    vm.input(frame, listOf(ScreenAction(ScreenActionKind.Type, text = "must not replay")))
                    fake.connected.value = false; runCurrent()
                    held.complete(Unit); runCurrent()
                    assertEquals(4, fake.inputs.size)
                    fake.connected.value = true; runCurrent()
                    frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                    assertEquals(4, fake.inputs.size)
                    val controlChanged = CompletableDeferred<Unit>(); fake.inputBlock = controlChanged
                    vm.input(frame, listOf(ScreenAction(ScreenActionKind.Type, text = "before handover"))); runCurrent()
                    vm.input(frame, listOf(ScreenAction(ScreenActionKind.Type, text = "after handover")))
                    fake.screens = fake.screens!!.map { it.copy(control = ScreenControl(2, "other")) }
                    vm.retry(); runCurrent(); controlChanged.complete(Unit); runCurrent()
                    assertEquals(5, fake.inputs.size)
                    assertFalse(vm.state.value.ownsControl)
                }
            }
        }

        test("queued input stops on partial failure and geometry change") {
            with(it) {
                run { fake, vm ->
                    fake.screens = listOf(ScreenInfo(fake.ref, "Screen", ScreenCapabilities(ScreenDelivery.Continuous, setOf("type", "key")), ScreenStatus.Ready, fake.control))
                    vm.retry(); runCurrent()
                    val frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                    val gate = CompletableDeferred<Unit>(); fake.inputBlock = gate
                    vm.input(frame, listOf(ScreenAction(ScreenActionKind.Type, text = "first"))); runCurrent()
                    vm.input(frame, listOf(ScreenAction(ScreenActionKind.Type, text = "second")))
                    fake.partial = true; gate.complete(Unit); runCurrent()
                    assertEquals(1, fake.inputs.size)
                    assertNull(vm.state.value.displayed)
                    assertContains(vm.state.value.error!!, "0 of 1")
                    fake.partial = false
                    val next = fake.frame(); fake.frames.emit(next); runCurrent(); vm.drawn(next); runCurrent()
                    val waiting = CompletableDeferred<Unit>(); fake.inputBlock = waiting
                    vm.input(next, listOf(ScreenAction(ScreenActionKind.Type, text = "before resize"))); runCurrent()
                    vm.input(next, listOf(ScreenAction(ScreenActionKind.Type, text = "stale geometry")))
                    val resized = next.copy(sequence = 2, sample = next.sample.copy(geometry = "resized"))
                    fake.frames.emit(resized); runCurrent(); vm.drawn(resized); runCurrent()
                    waiting.complete(Unit); runCurrent()
                    assertEquals(2, fake.inputs.size)
                }
            }
        }

        test("keys sent from an older frame still arrive but pointer input does not") {
            with(it) {
                run { fake, vm ->
                    fake.screens = listOf(ScreenInfo(fake.ref, "Screen", ScreenCapabilities(ScreenDelivery.Continuous, setOf("tap", "key")), ScreenStatus.Ready, fake.control))
                    vm.retry(); runCurrent()
                    val old = fake.frame(); fake.frames.emit(old); runCurrent(); vm.drawn(old); runCurrent()
                    val newer = fake.frame().copy(sequence = old.sequence + 1); fake.frames.emit(newer); runCurrent(); vm.drawn(newer); runCurrent()
                    vm.input(old, listOf(ScreenAction(ScreenActionKind.Tap, x = 10, y = 20))); runCurrent()
                    assertTrue(fake.inputs.isEmpty())
                    vm.input(old, listOf(ScreenAction(ScreenActionKind.Key, key = "Home"))); runCurrent()
                    assertEquals(1, fake.inputs.size)
                }
            }
        }

        test("successful input keeps stream and consumes sequences in order") {
            with(it) {
                run { fake, vm ->
                    val frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                    val epoch = fake.epoch
                    val actions = listOf(ScreenAction(ScreenActionKind.Tap, x = 10, y = 20))
                    vm.input(frame, actions); runCurrent()
                    assertTrue(vm.state.value.interactive, vm.state.value.toString())
                    vm.input(frame, actions); runCurrent()
                    assertEquals(listOf(0L, 1L), fake.inputs.map { it.input.sequence })
                    assertEquals(epoch, fake.epoch)
                }
            }
        }

        test("partial batch is never replayed and requires fresh draw") {
            with(it) {
                run { fake, vm ->
                    val frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                    fake.partial = true
                    val actions = listOf(ScreenAction(ScreenActionKind.Tap, x = 10, y = 20))
                    vm.input(frame, actions); vm.input(frame, actions); runCurrent()
                    assertEquals(1, fake.inputs.size)
                    assertTrue(vm.state.value.error!!.contains("0 of 1"))
                    assertFalse(vm.state.value.interactive)
                    vm.input(frame, actions); runCurrent(); assertEquals(1, fake.inputs.size)
                }
            }
        }

        test("suspended hold and another device never enable input") {
            with(it) {
                run { fake, vm ->
                    fake.control = ScreenControl(2, "other", suspended = true)
                    vm.retry(); runCurrent()
                    val frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                    assertTrue(vm.state.value.control.suspended)
                    assertFalse(vm.state.value.interactive)
                    fake.control = ScreenControl(3, "other")
                    vm.retry(); runCurrent()
                    val fresh = fake.frame(); fake.frames.emit(fresh); runCurrent(); vm.drawn(fresh); runCurrent()
                    assertFalse(vm.state.value.interactive)
                }
            }
        }

        test("frame arriving before watch reply is retained and duplicate draw is harmless") {
            with(it) {
                run { fake, vm ->
                    fake.emitWhileStarting = true
                    vm.retry(); runCurrent()
                    assertNotNull(vm.state.value.frame)
                    val frame = fake.frame()
                    vm.drawn(frame); vm.drawn(frame); runCurrent()
                    assertTrue(vm.state.value.interactive)
                    assertNull(vm.state.value.error)
                }
            }
        }

        test("leaving destination stops watches without handback") {
            with(it) {
                run { fake, vm ->
                    val previous = fake.frame()
                    vm.visible(false); runCurrent()
                    assertTrue(fake.watches.isEmpty())
                    assertEquals("device", fake.control.holder)
                    fake.frames.emit(previous); runCurrent()
                    assertNull(vm.state.value.frame)
                    vm.visible(true); runCurrent()
                    assertEquals(1, fake.watches.size)
                    assertTrue(fake.epoch > 1)
                    fake.frames.emit(previous); runCurrent()
                    assertNull(vm.state.value.frame)
                }
            }
        }

        test("control generation change requires fresh draw") {
            with(it) {
                run { fake, vm ->
                    val frame = fake.frame(); fake.frames.emit(frame); runCurrent(); vm.drawn(frame); runCurrent()
                    fake.control = ScreenControl(2, "other")
                    fake.changes.emit(null); runCurrent()
                    assertNull(vm.state.value.displayed)
                    assertFalse(vm.state.value.interactive)
                }
            }
        }

        test("selection rejects foreign owner and old watch frame") {
            with(it) {
                run { fake, vm ->
                    val original = vm.state.value.selected
                    vm.select(ScreenRef("browser", "foreign", BrowserOwner(AgentId("a"))))
                    assertEquals(original, vm.state.value.selected)
                    val second = ScreenRef("computer", "two")
                    fake.screens = vm.state.value.screens + vm.state.value.screens.first().copy(ref = second)
                    vm.retry(); runCurrent()
                    val old = fake.frame()
                    vm.select(second); runCurrent()
                    fake.frames.emit(old); runCurrent()
                    assertNull(vm.state.value.frame)
                }
            }
        }
    }
}
