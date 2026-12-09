package kinuvo.protocol.voice

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.ProtocolJson
import kotlin.test.assertEquals

val LiveCallTest by testSuite {
    test("updates keep their wire shapes") {
        fun encode(update: LiveCallUpdate) = ProtocolJson.encodeToString(LiveCallUpdate.serializer(), update)
        assertEquals("""{"type":"phase","callId":"c","phase":"Thinking"}""", encode(LiveCallUpdate.Phase("c", LiveCallPhase.Thinking)))
        assertEquals("""{"type":"transcript","callId":"c","item":"t1","text":"Hi","user":true,"final":false}""", encode(LiveCallUpdate.Transcript("c", "t1", "Hi", true, final = false)))
        assertEquals("""{"type":"ended","callId":"c","error":"The call dropped."}""", encode(LiveCallUpdate.Ended("c", "The call dropped.")))
        assertEquals(LiveCallUpdate.Ended("c"), ProtocolJson.decodeFromString(LiveCallUpdate.serializer(), """{"type":"ended","callId":"c"}"""))
    }

    test("an older server setup has no live calls") {
        assertEquals(VoiceSetup(), ProtocolJson.decodeFromString(VoiceSetup.serializer(), """{"speechToSpeech":true}"""))
        assertEquals(VoiceSetup(transcriber = true), ProtocolJson.decodeFromString(VoiceSetup.serializer(), """{"transcriber":true,"speechToSpeech":true}"""))
    }

    test("a setup no longer claims server held speech to speech") {
        assertEquals("""{"transcriber":false,"processor":false,"synthesizer":false,"liveCalls":true}""", ProtocolJson.encodeToString(VoiceSetup.serializer(), VoiceSetup(liveCalls = true)))
    }
}
