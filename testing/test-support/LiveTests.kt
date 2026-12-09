package kinuvo.testing

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testPlatform

fun TestConfig.onlyIfEnv(name: String, expected: String? = "1"): TestConfig {
    val value = testPlatform.environment(name)
    return if (if (expected == null) !value.isNullOrBlank() else value == expected) this else disable()
}
