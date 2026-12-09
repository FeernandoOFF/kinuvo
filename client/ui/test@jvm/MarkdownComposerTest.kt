@file:OptIn(ExperimentalTestApi::class)

package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import kotlinx.coroutines.awaitCancellation
import java.util.concurrent.atomic.AtomicInteger
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import kinuvo.ui.design.Composer
import kinuvo.ui.design.KinuvoTheme
import kinuvo.ui.design.StreamingMarkdown
import kinuvo.ui.design.usesCommandKey
import kinuvo.ui.e2e.runPhoneTest
import kotlin.test.assertEquals

val MarkdownComposerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("keeps input session while typing and updating highlights") {
        runPhoneTest {
            val state = TextFieldState()
            val sessions = AtomicInteger()
            var hint by mutableStateOf("Before")
            val interceptor = PlatformTextInputInterceptor { _, _ ->
                sessions.incrementAndGet()
                awaitCancellation()
            }
            setContent {
                InterceptPlatformTextInput(interceptor) {
                    KinuvoTheme { Composer(false, {}, {}, state = state, hint = hint) }
                }
            }
            val input = onNodeWithContentDescription("Message")
            input.performClick()
            waitUntil { sessions.get() > 0 }
            val initialSessions = sessions.get()
            for (character in "**bold**") {
                input.performTextInput(character.toString())
                waitForIdle()
            }
            waitUntil(timeoutMillis = 5_000) {
                val results = mutableListOf<TextLayoutResult>()
                input.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
                results.any { result -> result.layoutInput.text.spanStyles.any { it.item.fontWeight == FontWeight.Bold } }
            }
            runOnIdle { hint = "After" }
            waitForIdle()
            runOnIdle {
                assertEquals("**bold**", state.text.toString())
                assertEquals(initialSessions, sessions.get())
            }
            repeat(8) {
                input.performKeyInput { pressKey(Key.Backspace) }
                waitForIdle()
            }
            runOnIdle {
                assertEquals("", state.text.toString())
                assertEquals(initialSessions, sessions.get())
            }
        }
    }

    test("applies styling after typing") {
        runPhoneTest {
            val state = TextFieldState()
            setContent { KinuvoTheme { Composer(false, {}, {}, state = state) } }
            val input = onNodeWithContentDescription("Message")
            input.performTextInput("**bold**")
            waitUntil(timeoutMillis = 5_000) {
                val results = mutableListOf<TextLayoutResult>()
                input.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
                results.any { result -> result.layoutInput.text.spanStyles.any { it.item.fontWeight == FontWeight.Bold } }
            }
            runOnIdle { assertEquals("**bold**", state.text.toString()) }
        }
    }

    test("sends markdown source and clears") {
        runPhoneTest {
            val state = TextFieldState()
            var sent = ""
            setContent { KinuvoTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Composer(false, { sent = it }, {}, state = state) } } }
            onNodeWithContentDescription("Message").performTextInput(" **bold** and `code` ")
            onNodeWithContentDescription("Send").performClick()
            runOnIdle {
                assertEquals("**bold** and `code`", sent)
                assertEquals("", state.text.toString())
            }
        }
    }

    test("return continues and ends task list") {
        runPhoneTest {
            val state = TextFieldState("- [x] Done", TextRange(10))
            setContent { KinuvoTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Composer(false, {}, {}, state = state) } } }
            val input = onNodeWithContentDescription("Message")
            input.performTextInput("\n")
            runOnIdle { assertEquals("- [x] Done\n- [ ] ", state.text.toString()) }
            input.performTextInput("\n")
            runOnIdle { assertEquals("- [x] Done\n", state.text.toString()) }
        }
    }

    test("paste does not continue list") {
        runPhoneTest {
            val state = TextFieldState()
            setContent { KinuvoTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Composer(false, {}, {}, state = state) } } }
            onNodeWithContentDescription("Message").performTextInput("- First\n")
            runOnIdle { assertEquals("- First\n", state.text.toString()) }
        }
    }

    test("selection formats markdown source") {
        runPhoneTest {
            val state = TextFieldState("hello", TextRange(5))
            setContent { KinuvoTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Composer(false, {}, {}, state = state) } } }
            onNodeWithContentDescription("Message").performClick().performTextInputSelection(TextRange(0, 5))
            onNode(hasContentDescription("Bold", substring = true)).performClick()
            runOnIdle { assertEquals("**hello**", state.text.toString()) }
        }
    }

    test("shift enter continues list and enter sends") {
        runPhoneTest {
            val state = TextFieldState("1. First", TextRange(8))
            var sent = ""
            setContent { KinuvoTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Composer(false, { sent = it }, {}, state = state) } } }
            val input = onNodeWithContentDescription("Message")
            input.performClick().performKeyInput {
                keyDown(Key.ShiftLeft)
                pressKey(Key.Enter)
                keyUp(Key.ShiftLeft)
            }
            runOnIdle { assertEquals("1. First\n2. ", state.text.toString()) }
            input.performTextInput("Second")
            input.performKeyInput { pressKey(Key.Enter) }
            runOnIdle { assertEquals("1. First\n2. Second", sent) }
        }
    }

    test("shortcuts toggle inline formatting") {
        runPhoneTest {
            val state = TextFieldState("hello", TextRange(5))
            setContent { KinuvoTheme { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Composer(false, {}, {}, state = state) } } }
            val input = onNodeWithContentDescription("Message")
            input.performClick().performTextInputSelection(TextRange(0, 5))
            val modifier = if (usesCommandKey) Key.MetaLeft else Key.CtrlLeft
            for ((key, marker) in listOf(Key.B to "**", Key.I to "*", Key.E to "`")) {
                input.performKeyInput { keyDown(modifier); pressKey(key); keyUp(modifier) }
                runOnIdle { assertEquals("${marker}hello$marker", state.text.toString()) }
                input.performKeyInput { keyDown(modifier); pressKey(key); keyUp(modifier) }
                runOnIdle { assertEquals("hello", state.text.toString()) }
            }
        }
    }

    test("streaming appends suffix and replaces changed source") {
        runPhoneTest {
            var text by mutableStateOf("Hello")
            setContent { KinuvoTheme { StreamingMarkdown(text) } }
            onNodeWithText("Hello").assertExists()
            runOnIdle { text = "Hello **world**" }
            onNodeWithText("Hello world").assertExists()
            runOnIdle { text = "**Changed**" }
            onNodeWithText("Changed").assertExists()
            onNodeWithText("Hello world").assertDoesNotExist()
        }
    }
}
