package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.execution.*
import kotlin.test.*

val ExecutionRegistryClaudeCodeTest by testSuite {
    fun connection(executable: String = "claude", model: String? = null) = HarnessConnection("claude", "Claude Code", ExecutionConnection.ClaudeCode(executable, model))

    test("a Claude Code connection with a plain executable and no model is saved") {
        val registry = ExecutionRegistry()
        registry.save(connection())
        registry.save(connection("/usr/local/bin/claude", "opus"))
        assertEquals("opus", (registry.catalog().connections.single().config.connection as ExecutionConnection.ClaudeCode).model)
    }

    test("a blank or option-like executable is rejected") {
        val registry = ExecutionRegistry()
        for (executable in listOf("", "  ", "-x", "--help")) assertFailsWith<IllegalArgumentException>(executable) { registry.save(connection(executable)) }
        assertTrue(registry.catalog().connections.isEmpty())
    }

    test("a blank or option-like model is rejected when one is given") {
        val registry = ExecutionRegistry()
        for (model in listOf("", " ", "-m")) assertFailsWith<IllegalArgumentException>(model) { registry.save(connection(model = model)) }
        assertTrue(registry.catalog().connections.isEmpty())
    }
}
