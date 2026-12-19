@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.harness.acp

import com.agentclientprotocol.rpc.RequestId
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.RunKind
import kotlin.test.*

private val voice = RunKind.Chat(voice = true)
private val chat = RunKind.Chat()
private fun id(n: Int) = RequestId.create(n)

val PromptContextTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("the kind is only known once the prompt is bound") {
        val context = PromptContext()
        assertNull(context.kind)
        context.dispatch(voice)
        assertNull(context.kind)
        context.sent(id(1))
        assertEquals(voice, context.kind)
        context.settled(id(1), accepted = false)
        assertNull(context.kind)
    }

    test("a refusal never brings back an older refused voice context") {
        val context = PromptContext()
        context.dispatch(voice)
        context.sent(id(1))
        context.cancelled()
        context.dispatch(chat)
        context.sent(id(2))
        assertEquals(chat, context.kind)
        context.settled(id(2), accepted = false)
        assertNull(context.kind)
        context.settled(id(1), accepted = false)
        assertNull(context.kind)
    }

    test("a superseded voice prompt that is never answered leaves nothing behind") {
        val context = PromptContext()
        context.dispatch(voice)
        context.sent(id(1))
        context.dispatch(chat)
        assertNull(context.kind)
        context.sent(id(2))
        assertEquals(chat, context.kind)
        context.settled(id(1), accepted = false)
        assertEquals(chat, context.kind)
        context.settled(id(2), accepted = false)
        assertNull(context.kind)
    }

    test("repeated supersession keeps only the latest prompt") {
        val context = PromptContext()
        repeat(1_000) { context.dispatch(voice); context.sent(id(it)) }
        repeat(999) { context.settled(id(it), accepted = false) }
        assertEquals(voice, context.kind)
        context.settled(id(999), accepted = false)
        assertNull(context.kind)
    }

    test("a prompt sent without a dispatch is never known") {
        val context = PromptContext()
        context.dispatch(voice)
        context.sent(id(1))
        context.sent(id(2))
        assertNull(context.kind)
    }

    test("an accepted prompt keeps its kind without voice until the next dispatch") {
        val context = PromptContext()
        context.dispatch(chat)
        context.sent(id(1))
        context.settled(id(1), accepted = true)
        assertSame(chat, context.kind)
        context.dispatch(voice)
        context.sent(id(2))
        context.settled(id(2), accepted = true)
        assertEquals(false, (context.kind as RunKind.Chat).voice)
        context.cancelled()
        assertNull(context.kind)
    }

    test("an accepted prompt's kind ends with its turn, but a prompt being sent keeps its own") {
        val context = PromptContext()
        context.dispatch(chat)
        context.sent(id(1))
        context.settled(id(1), accepted = true)
        context.ended()
        assertNull(context.kind)
        context.dispatch(voice)
        context.sent(id(2))
        context.ended()
        assertEquals(voice, context.kind)
    }
}
