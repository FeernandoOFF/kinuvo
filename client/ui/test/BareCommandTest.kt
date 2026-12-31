package kinuvo.ui

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.ui.session.bareCommand

import kotlin.test.assertEquals

val BareCommandTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a harness's shell wrapper is left out") {
        assertEquals("ls -la\npwd", bareCommand("/bin/zsh -lc 'ls -la\npwd'"))
        assertEquals("echo hi", bareCommand("bash -c \"echo hi\""))
    }

    test("other commands stay whole") {
        assertEquals("git status", bareCommand("git status"))
        assertEquals("bash script.sh 'a'", bareCommand("bash script.sh 'a'"))
    }
}
