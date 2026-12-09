package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.writeAtomically
import kotlin.test.assertEquals

private class EnvTestFixture {
    val home = TestHome()
    val files = home.files
}

val EnvTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { EnvTestFixture() } asContextForEach {
        test("parses comments export and quotes") {
            with(it) {
                val text = listOf(
                    "# comment",
                    "export TOKEN=abc",
                    "PLAIN = value # trailing",
                    "DOUBLE=\"a # b\\nc\"",
                    "SINGLE='\${NOT_EXPANDED}'",
                    "not a line",
                ).joinToString("\n")
                assertEquals(
                    mapOf("TOKEN" to "abc", "PLAIN" to "value", "DOUBLE" to "a # b\nc", "SINGLE" to "\${NOT_EXPANDED}"),
                    parseDotEnv(text),
                )
            }
        }

        test("agent file overrides shared and process wins", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    writeAtomically(files.sharedEnv, "A=shared\nB=shared\nC=shared")
                    writeAtomically(files.env(home.agent.id), "B=agent\nC=agent")
                    val env = files.loadEnv(home.agent.id, process = mapOf("C" to "process"))
                    assertEquals(mapOf("A" to "shared", "B" to "agent", "C" to "process"), env)
                    assertEquals("shared/agent/process", Secrets().expand("\${A}/\${B}/\${C}", env, "test"))
                }
            }
        }

        test("missing files are empty") {
            with(it) {
                assertEquals(mapOf("X" to "1"), files.loadEnv(home.agent.id, process = mapOf("X" to "1")))
            }
        }
    }
}
