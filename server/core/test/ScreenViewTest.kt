package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.ScreenGate
import kinuvo.protocol.screen.*
import kotlin.test.*

private class ScreenViewTestFixture {
    val ref = ScreenRef("test", "one")
    fun sample(image: String, geometry: String = "geometry") = ScreenSample(image, 100, 100, geometry)
    fun ack(frame: ScreenFrame) = ScreenFrameAck(frame.subscription, frame.epoch, frame.sequence)
}

val ScreenViewTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ScreenViewTestFixture() } asContextForEach {
        test("slow viewer keeps only latest and cannot ack old epoch", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val slow = ScreenView(ref, "slow", "epoch", 10)
                    val fast = ScreenView(ref, "fast", "epoch")
                    slow.offer(sample("one"))
                    val first = assertNotNull(slow.poll())
                    repeat(100) { slow.offer(sample("$it")); fast.offer(sample("$it")) }
                    assertNull(slow.poll())
                    assertEquals("99", fast.poll()?.sample?.image)
                    assertFailsWith<IllegalStateException> { slow.ack(ack(first).copy(epoch = "previous")) }
                    slow.ack(ack(first))
                    slow.offer(sample("over-budget-image"))
                    assertEquals("99", slow.poll()?.sample?.image)
                    slow.close()
                    assertNull(slow.poll())
                    assertFailsWith<IllegalStateException> { slow.ack(ack(first)) }
                }
            }
        }

        test("disconnect during batch stops remaining actions", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val view = ScreenView(ref, "view", "epoch")
                    val gate = ScreenGate()
                    val held = gate.acquire("device", 0)
                    view.offer(sample("image"))
                    val frame = assertNotNull(view.poll())
                    view.ack(ack(frame))
                    val input = ScreenInput(ack(frame), "geometry", held.generation, 0,
                        List(3) { ScreenAction(ScreenActionKind.Key, key = "enter") })
                    var calls = 0
                    val result = view.input("device", input, gate) { calls++; gate.disconnect("device") }
                    assertEquals(1, calls)
                    assertEquals(1, result.applied)
                    assertTrue(gate.state.value.suspended)
                }
            }
        }

        test("input binds holder frame geometry and consumes failed batch", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val view = ScreenView(ref, "view", "epoch")
                    val gate = ScreenGate()
                    val held = gate.acquire("device", 0)
                    view.offer(sample("image"))
                    val frame = assertNotNull(view.poll())
                    view.ack(ack(frame))
                    val input = ScreenInput(ack(frame), "geometry", held.generation, 0,
                        listOf(ScreenAction(ScreenActionKind.Tap, x = 10, y = 10), ScreenAction(ScreenActionKind.Type, text = "test")))
                    assertFailsWith<IllegalStateException> { view.input("other", input, gate) {} }
                    var calls = 0
                    assertEquals(1, view.input("device", input, gate) { if (++calls == 2) error("driver failure") }.applied)
                    assertFailsWith<IllegalArgumentException> { view.input("device", input, gate) {} }
                    view.offer(sample("new", "rotated"))
                    assertFailsWith<IllegalStateException> { view.input("device", input.copy(sequence = 1), gate) {} }
                    gate.disconnect("device")
                    assertFailsWith<IllegalStateException> { view.input("device", input.copy(sequence = 1), gate) {} }
                }
            }
        }
    }
}
