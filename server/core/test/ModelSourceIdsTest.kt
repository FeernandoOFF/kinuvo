package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.harness.ModelPolicy
import kinuvo.server.providers.checkModelSources
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class ModelSourceIdsTestFixture {
    fun source(id: String) = object : ModelPolicy { override val id = id }
}

val ModelSourceIdsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ModelSourceIdsTestFixture() } asContextForEach {
        test("unique ids pass") {
            with(it) {
                checkModelSources(listOf(source("openai"), source("custom/local")))
            }
        }

        test("a repeated id fails naming it") {
            with(it) {
                val error = assertFailsWith<IllegalArgumentException> { checkModelSources(listOf(source("openai"), source("custom/local"), source("openai"))) }
                assertTrue("openai" in error.message.orEmpty())
            }
        }
    }
}
