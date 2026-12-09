package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.test.*

private class ServeOptionsTestFixture {
    fun env(vararg pairs: Pair<String, String>): (String) -> String? = pairs.toMap()::get
}

val ServeOptionsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServeOptionsTestFixture() } asContextForEach {
        test("coolify url yields the first valid https origin") {
            with(it) {
                assertEquals("https://app.example.com", coolifyOrigin("https://app.example.com"))
                assertEquals("https://b.example.com", coolifyOrigin("http://a.example.com, https://b.example.com/path,https://c.example.com"))
                assertEquals("https://app.example.com:8443", coolifyOrigin("https://app.example.com:8443/"))
                for (bad in listOf(null, "", "  ", "http://a.example.com", "not a url", "https://", "https://u@a.example.com", ",,")) assertNull(coolifyOrigin(bad), bad)
            }
        }

        test("public url is the option then the env and never coolify") {
            with(it) {
                val both = env("KINUVO_PUBLIC_URL" to "https://env.example.com", "COOLIFY_URL" to "https://coolify.example.com")
                assertEquals("https://option.example.com", publicUrl("https://option.example.com", both))
                assertEquals("https://env.example.com", publicUrl("  ", both))
                assertNull(publicUrl(null, env("COOLIFY_URL" to "https://coolify.example.com")))
                assertNull(publicUrl(null, env()))
            }
        }
    }
}
