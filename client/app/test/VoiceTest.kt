package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.coroutineContext

import kinuvo.app.session.*

import kotlin.test.assertEquals

val VoiceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("speech chunks keep words and surrogate pairs together") {
        val text = "hello ".repeat(60).trim()
        val chunks = speechChunks(text)
        assertEquals(text, chunks.joinToString(" "))
        assertEquals(true, chunks.all { it.length <= 240 && it.endsWith("hello") })
        val emoji = "a".repeat(239) + "😀 tail"
        assertEquals(emoji, speechChunks(emoji).joinToString(""))
    }

    test("speaks only finished sentences") {
        val text = "Sure. It's 3.5 km away! Want the"
        assertEquals(listOf("Sure.".length, "Sure. It's 3.5 km away!".length), sentenceEnds(text, 0))
        assertEquals(listOf("Sure. It's 3.5 km away!".length), sentenceEnds(text, "Sure.".length))
        assertEquals(emptyList(), sentenceEnds(text, text.length))
        assertEquals(listOf("One\n".length), sentenceEnds("One\nTwo", 0))
    }

    test("reads markdown as plain text") {
        assertEquals("Buy milk\nCall Ana, see notes", speakable("- **Buy** milk\n1. Call `Ana`, see [notes](https://x.y)"))
    }

    test("only recent words that arent the reply interrupt it") {
        val said = words("Sure, the weather in Dublin is mild today with light rain later").toSet()
        assertEquals(false, interrupts("the weather in dublin is mild today", said))
        assertEquals(false, interrupts("sure the whether in dub lynn is mild today with light rain", said))
        assertEquals(false, interrupts("keen of oh weather in dub lynn is mild today with light rain later", said))
        assertEquals(true, interrupts("the weather in dublin wait stop that what about cork", said))
    }

    test("splits words") {
        assertEquals(listOf("hello", "whos", "there"), words("Hello, who's there?"))
    }
}

private open class FakeSpeech : Transcriber {
    var onPartial: (String) -> Unit = {}
    var onFinal: (String) -> Unit = {}
    var onError: (String) -> Unit = {}
    var stops = 0
    override fun authorize(completion: (String?) -> Unit) = completion(null)
    override fun listen(untilPause: Boolean, onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit) {
        this.onPartial = onPartial; this.onFinal = onFinal; this.onError = onError
    }
    override fun stop() { stops++ }
}


val DictationTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("offline dictation finalizes on toggle and drops callbacks after disposal") {
        var complete: (String) -> Unit = {}
        val speech = object : FakeSpeech() {
            override fun finish(text: String, onFinal: (String) -> Unit, onError: (String) -> Unit) { complete = onFinal }
        }
        val dictation = DictationViewModel(speech)
        dictation.toggle()
        dictation.toggle()
        assertEquals(true, dictation.state.value.finishing)
        complete("Offline words")
        assertEquals(DictationState(text = "Offline words"), dictation.state.value)
        dictation.toggle()
        dictation.toggle()
        val old = complete
        dictation.stop()
        dictation.toggle()
        old("Stale words")
        assertEquals(DictationState(dictating = true), dictation.state.value)
        dictation.stop()
    }

    test("keeps the final words after stopping") {
        val speech = FakeSpeech()
        val dictation = DictationViewModel(speech)
        dictation.toggle()
        speech.onPartial("call me")
        speech.onFinal("Call me back.")
        assertEquals(DictationState(dictating = false, text = "Call me back."), dictation.state.value)
        assertEquals(1, speech.stops)
        dictation.discard()
        assertEquals(DictationState(), dictation.state.value)
    }

    test("dictation goes after the draft and keeps edits made meanwhile") {
        var draft = DictationDraft("Hi")
        draft = draft.next("Hi", "call me")
        assertEquals("Hi call me", draft.shown)
        draft = draft.next(draft.shown, "call me back")
        assertEquals("Hi call me back", draft.shown)
        draft = draft.next("Hi, call me later", "call me back tomorrow")
        assertEquals("Hi, call me later tomorrow", draft.shown)
        draft = draft.next(draft.shown, "call me back tomorrow at 5")
        assertEquals("Hi, call me later tomorrow at 5", draft.shown)
    }

    test("an error releases the microphone") {
        val speech = FakeSpeech()
        val dictation = DictationViewModel(speech)
        dictation.toggle()
        speech.onError("Speech recognition is unavailable")
        assertEquals(DictationState(error = "Speech recognition is unavailable"), dictation.state.value)
        assertEquals(1, speech.stops)
    }
}
