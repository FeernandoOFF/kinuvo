package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

val ClaudeCodeArgvTest by testSuite {
    val base = listOf("claude", "--output-format", "stream-json", "--verbose", "--input-format", "stream-json", "--permission-prompt-tool=stdio", "--permission-mode", "default")

    test("minimal launch uses the stdio permission prompt in default mode") {
        assertEquals(base, ClaudeCodeLaunchOptions().argv())
    }

    test("optional flags") {
        val options = ClaudeCodeLaunchOptions(
            executable = "/opt/claude",
            resume = "sess-1",
            model = "opus",
            includePartialMessages = true,
            tools = listOf("Read", "Bash"),
            allowedTools = listOf("Read"),
            disallowedTools = listOf("Task", "WebFetch"),
            mcpConfig = """{"mcpServers":{}}""",
            settingSources = emptyList(),
        )
        assertEquals(
            listOf("/opt/claude") + base.drop(1) + listOf(
                "--resume", "sess-1", "--model", "opus", "--include-partial-messages", "--tools", "Read,Bash",
                "--allowedTools", "Read", "--disallowedTools", "Task,WebFetch",
                "--mcp-config", """{"mcpServers":{}}""", "--strict-mcp-config", "--setting-sources", "",
            ),
            options.argv(),
        )
    }

    test("bypass and classifier modes are rejected") {
        for (mode in listOf("bypassPermissions", "auto", "BypassPermissions", "", "default --dangerously-skip-permissions")) {
            assertFailsWith<IllegalArgumentException>(mode) { ClaudeCodePermissionMode.fromWire(mode) }
        }
        assertEquals(ClaudeCodePermissionMode.AcceptEdits, ClaudeCodePermissionMode.fromWire("acceptEdits"))
    }

    test("no launch ever carries a bypass flag") {
        val argv = ClaudeCodeLaunchOptions(permissionMode = ClaudeCodePermissionMode.DontAsk, allowedTools = listOf("Read")).argv()
        assertFalse(argv.any { "bypass" in it.lowercase() || "skip-permissions" in it })
    }

    test("flag-like values are rejected") {
        assertFailsWith<IllegalArgumentException> { ClaudeCodeLaunchOptions(resume = "--dangerously-skip-permissions") }
        assertFailsWith<IllegalArgumentException> { ClaudeCodeLaunchOptions(model = "--x") }
        assertFailsWith<IllegalArgumentException> { ClaudeCodeLaunchOptions(allowedTools = listOf("--allow-dangerously-skip-permissions")) }
        assertFailsWith<IllegalArgumentException> { ClaudeCodeLaunchOptions(executable = " ") }
    }
}
