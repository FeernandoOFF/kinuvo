package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.LiveCallProvider
import kinuvo.server.plugin.LiveCallStart
import kinuvo.server.plugin.VoiceContext
import kinuvo.server.plugin.VoiceProviders
import kinuvo.protocol.voice.VoiceSetup
import kotlin.test.assertEquals

val VoiceProvidersTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("the device does what the server does not") {
        assertEquals(VoiceSetup(), VoiceProviders().setup)
        assertEquals(VoiceSetup(transcriber = true), VoiceProviders(transcriber = { "hi" }).setup)
        assertEquals(VoiceSetup(liveCalls = true), VoiceProviders(liveCalls = object : LiveCallProvider {
            override suspend fun available() = true
            override suspend fun start(context: VoiceContext, offerSdp: String): LiveCallStart = error("Not started")
        }).setup)
    }
}
