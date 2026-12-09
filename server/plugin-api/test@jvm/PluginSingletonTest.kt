package kinuvo.server.plugin

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.plugin.PluginDefinition
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class PluginSingletonTestFixture {
    fun plugin(id: String, check: ExecCheck? = null) = object : ServerPlugin {
        override val definition = PluginDefinition(id, id)
        override val execCheck = check
    }

    val check = ExecCheck { _, _ -> error("Not used") }
}

val PluginSingletonTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { PluginSingletonTestFixture() } asContextForEach {
        test("a second plugin of a singleton capability fails naming both") {
            with(it) {
                val error = assertFailsWith<IllegalArgumentException> { listOf(plugin("a", check), plugin("b"), plugin("c", check)).checkPluginInstances() }
                val message = error.message.orEmpty()
                assertTrue("execCheck" in message && "a/default" in message && "c/default" in message && "b/default" !in message, message)
            }
        }

        test("one of each singleton capability passes") {
            with(it) {
                listOf(plugin("a", check), plugin("b")).checkPluginInstances()
            }
        }
    }
}
