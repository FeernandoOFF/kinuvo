package kinuvo.ui

import kinuvo.ui.RevealGestureTestFixture.GestureScene

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.ui.settings.*
import kinuvo.ui.navigation.*

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import kinuvo.ui.design.KinuvoTheme
import kinuvo.ui.design.Reveal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class RevealGestureTestFixture {
    class GestureScene(initiallyOpen: Boolean = false, scroll: ScrollState? = null, vertical: Boolean = false) : AutoCloseable {
        val open = mutableStateOf(initiallyOpen)
        val haptics = mutableListOf<HapticFeedbackType>()
        private val feedback = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { haptics += hapticFeedbackType }
        }
        var contentX = 0f
        private var time = 0L
        private val scene = ImageComposeScene(390, 844, Density(1f), content = {
            CompositionLocalProvider(LocalHapticFeedback provides feedback) {
                KinuvoTheme(dark = false) {
                    Reveal(open.value, { open.value = it }, behind = { Box(Modifier.fillMaxSize()) }) {
                        Box(Modifier.fillMaxSize().onGloballyPositioned { contentX = it.positionInRoot().x }) {
                            if (scroll != null) Box(Modifier.fillMaxSize().then(if (vertical) Modifier.verticalScroll(scroll) else Modifier.horizontalScroll(scroll))) {
                                Box(if (vertical) Modifier.height(2000.dp).fillMaxWidth() else Modifier.width(1000.dp).fillMaxSize())
                            }
                        }
                    }
                }
            }
        })

        init { scene.render(0) }

        fun event(type: PointerEventType, x: Float, delay: Long = 200, y: Float = 300f) {
            time += delay
            scene.sendPointerEvent(type, Offset(x, y), timeMillis = time, type = PointerType.Touch)
            scene.render(time * 1_000_000)
        }

        fun frame(delay: Long) {
            time += delay
            scene.render(time * 1_000_000)
        }

        override fun close() = scene.close()
    }
}

val RevealGestureTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { RevealGestureTestFixture() } asContextForEach {
        test("slow edge swipe follows the finger and opens") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    GestureScene().use {
                        it.event(PointerEventType.Press, 1f)
                        it.event(PointerEventType.Move, 30f)
                        it.event(PointerEventType.Move, 60f)
                        it.event(PointerEventType.Move, 200f, 1100)
                        assertEquals(199f, it.contentX, 1f)
                        it.event(PointerEventType.Release, 200f, 500)
                        assertTrue(it.open.value)
                        assertEquals(listOf(HapticFeedbackType.SegmentFrequentTick), it.haptics)
                    }
                }
            }
        }

        test("short peek returns to the chat") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    GestureScene().use {
                        it.event(PointerEventType.Press, 1f)
                        it.event(PointerEventType.Move, 60f, 1000)
                        assertEquals(59f, it.contentX, 1f)
                        it.event(PointerEventType.Release, 60f, 500)
                        it.frame(1000)
                        assertFalse(it.open.value)
                        assertEquals(0f, it.contentX, 1f)
                        assertTrue(it.haptics.isEmpty())
                    }
                }
            }
        }

        test("chat strip can be dragged closed") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    GestureScene(initiallyOpen = true).use {
                        assertEquals(342f, it.contentX, 1f)
                        it.event(PointerEventType.Press, 375f)
                        it.event(PointerEventType.Move, 330f)
                        it.event(PointerEventType.Move, 100f, 1000)
                        it.event(PointerEventType.Release, 100f, 500)
                        it.frame(1000)
                        assertFalse(it.open.value)
                        assertEquals(0f, it.contentX, 1f)
                        assertEquals(listOf(HapticFeedbackType.SegmentFrequentTick), it.haptics)
                    }
                }
            }
        }

        test("sidebar state changes tick once each") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    GestureScene().use {
                        assertTrue(it.haptics.isEmpty())
                        it.open.value = true
                        it.frame(1000)
                        it.frame(1000)
                        assertEquals(listOf(HapticFeedbackType.SegmentFrequentTick), it.haptics)
                        it.open.value = false
                        it.frame(1000)
                        it.frame(1000)
                        assertEquals(List(2) { HapticFeedbackType.SegmentFrequentTick }, it.haptics)
                    }
                }
            }
        }

        test("touching an opening animation pauses it and allows reversal") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    GestureScene().use {
                        it.event(PointerEventType.Press, 1f)
                        it.event(PointerEventType.Move, 240f, 1000)
                        it.event(PointerEventType.Release, 240f, 500)
                        assertTrue(it.open.value)
                        it.event(PointerEventType.Press, 375f, 10)
                        val paused = it.contentX
                        it.frame(200)
                        assertEquals(paused, it.contentX, 1f)
                        it.event(PointerEventType.Move, 300f)
                        it.event(PointerEventType.Move, 90f, 1000)
                        it.event(PointerEventType.Release, 90f, 500)
                        it.frame(1000)
                        assertFalse(it.open.value)
                        assertEquals(0f, it.contentX, 1f)
                    }
                }
            }
        }

        data class Swipe(val name: String, val open: Boolean, val start: Float, val moves: List<Float>, val step: Long)
        for (swipe in listOf(
            Swipe("short fast flick opens", false, 1f, listOf(30f, 55f, 80f), 20),
            Swipe("medium speed swipe opens before halfway", false, 1f, listOf(11f, 21f, 31f, 41f, 51f, 61f, 71f, 81f), 30),
            Swipe("medium speed swipe closes before halfway", true, 375f, listOf(365f, 355f, 345f, 335f, 325f, 315f, 305f, 295f), 30),
        )) {
            test(swipe.name) {
                javax.swing.SwingUtilities.invokeAndWait {
                    GestureScene(initiallyOpen = swipe.open).use { scene ->
                        scene.event(PointerEventType.Press, swipe.start)
                        for (x in swipe.moves) scene.event(PointerEventType.Move, x, swipe.step)
                        scene.event(PointerEventType.Release, swipe.moves.last(), 5)
                        assertEquals(!swipe.open, scene.open.value)
                        scene.frame(1000)
                        assertEquals(if (swipe.open) 0f else 342f, scene.contentX, 1f)
                    }
                }
            }
        }

        test("vertical edge swipe still scrolls the chat") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val scroll = ScrollState(0)
                    GestureScene(scroll = scroll, vertical = true).use {
                        it.event(PointerEventType.Press, 1f, y = 500f)
                        it.event(PointerEventType.Move, 1f, y = 400f)
                        it.event(PointerEventType.Move, 1f, y = 200f)
                        it.event(PointerEventType.Release, 1f, 500, y = 200f)
                        assertFalse(it.open.value)
                        assertEquals(0f, it.contentX, 1f)
                        assertTrue(scroll.value > 0)
                    }
                }
            }
        }

        test("sideways content keeps center swipes") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val scroll = ScrollState(200)
                    GestureScene(scroll = scroll).use {
                        it.event(PointerEventType.Press, 160f)
                        it.event(PointerEventType.Move, 200f)
                        it.event(PointerEventType.Move, 300f)
                        it.event(PointerEventType.Release, 300f, 500)
                        assertFalse(it.open.value)
                        assertEquals(0f, it.contentX, 1f)
                        assertTrue(scroll.value < 200)
                    }
                }
            }
        }

        test("edge swipes reveal even over sideways content") {
            with(it) {
                javax.swing.SwingUtilities.invokeAndWait {
                    val scroll = ScrollState(200)
                    GestureScene(scroll = scroll).use {
                        it.event(PointerEventType.Press, 1f)
                        it.event(PointerEventType.Move, 30f)
                        it.event(PointerEventType.Move, 200f, 1100)
                        it.event(PointerEventType.Release, 200f, 500)
                        assertTrue(it.open.value)
                        assertEquals(200, scroll.value)
                    }
                }
            }
        }
    }
}
