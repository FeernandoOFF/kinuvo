package kinuvo.app.session

import kinuvo.app.session.AiConsentTestFixture.MemoryPreferences

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.Preferences
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class AiConsentTestFixture {
    class MemoryPreferences : Preferences {
        private val values = mutableMapOf<String, String>()
        override fun get(key: String) = values[key]
        override fun set(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
        override fun clear() { values.clear() }
    }
}

val AiConsentTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AiConsentTestFixture() } asContextForEach {
        test("local inference does not ask to send data to third parties") {
            with(it) {
                val consent = AiConsent(MemoryPreferences(), true)
                assertFalse(consent.needed("local"))
                assertFalse(consent.needed("apple"))
                assertTrue(consent.needed("openai"))
            }
        }

        test("granting one provider does not authorize another") {
            with(it) {
                val preferences = MemoryPreferences()
                AiConsent(preferences, true).grant("openai")
                val afterRestart = AiConsent(preferences, true)
                assertFalse(afterRestart.needed("openai"))
                assertTrue(afterRestart.needed("custom/private-server"))
            }
        }
    }
}
