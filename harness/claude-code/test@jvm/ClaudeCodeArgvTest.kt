package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

val ClaudeCodeArgvTest by testSuite {
    val profile = listOf(
        "--output-format", "stream-json", "--verbose", "--input-format", "stream-json", "--permission-prompt-tool=stdio",
        "--permission-mode", "default", "--include-partial-messages",
        "--tools", "Bash,Read,Glob,Grep,Edit,Write,WebFetch,WebSearch",
        "--disallowedTools", "Task,Agent,TodoWrite,MultiEdit,NotebookEdit,Skill,SlashCommand,AskUserQuestion,EnterPlanMode,ExitPlanMode,TaskCreate,TaskUpdate,TaskGet,TaskList,TaskOutput,TaskStop,KillShell,Monitor,PowerShell,ToolSearch,ListMcpResourcesTool,ReadMcpResourceTool",
        "--setting-sources", "",
        "--strict-mcp-config", "--mcp-config", """{"mcpServers":{}}""", "--disable-slash-commands",
    )

    test("every launch carries the exact restricted profile, with an empty setting-sources argument") {
        assertEquals(listOf("claude") + profile, ClaudeCodeLaunchOptions().argv())
        assertEquals("", ClaudeCodeLaunchOptions().argv().let { it[it.indexOf("--setting-sources") + 1] })
    }

    test("executable, model and resume are the only free choices") {
        assertEquals(listOf("/opt/claude") + profile + listOf("--model", "opus", "--resume", "sess-1"), ClaudeCodeLaunchOptions("/opt/claude", model = "opus", resume = "sess-1").argv())
    }

    test("the environment turns off background work, agent view and auto memory") {
        assertEquals(mapOf("CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" to "1", "CLAUDE_CODE_DISABLE_AGENT_VIEW" to "1", "CLAUDE_CODE_DISABLE_AUTO_MEMORY" to "1"), ClaudeCodeEnvironment)
    }

    test("enabled and disabled tools do not overlap, and Bash and the file tools are the enabled ones") {
        assertTrue(EnabledNativeTools.intersect(DisabledNativeTools).isEmpty())
        assertEquals(setOf("Bash", "Read", "Glob", "Grep", "Edit", "Write", "WebFetch", "WebSearch"), EnabledNativeTools)
    }

    test("bypass and classifier modes are rejected") {
        for (mode in listOf("bypassPermissions", "auto", "BypassPermissions", "", "default --dangerously-skip-permissions")) {
            assertFailsWith<IllegalArgumentException>(mode) { ClaudeCodePermissionMode.fromWire(mode) }
        }
        assertEquals(ClaudeCodePermissionMode.AcceptEdits, ClaudeCodePermissionMode.fromWire("acceptEdits"))
    }

    test("no launch ever carries a bypass or allow flag") {
        val argv = ClaudeCodeLaunchOptions(permissionMode = ClaudeCodePermissionMode.DontAsk).argv()
        assertFalse(argv.any { "bypass" in it.lowercase() || "skip-permissions" in it || it == "--allowedTools" })
    }

    test("flag-like values are rejected") {
        assertFailsWith<IllegalArgumentException> { ClaudeCodeLaunchOptions(resume = "--dangerously-skip-permissions") }
        assertFailsWith<IllegalArgumentException> { ClaudeCodeLaunchOptions(model = "--x") }
        assertFailsWith<IllegalArgumentException> { ClaudeCodeLaunchOptions(executable = " ") }
    }
}
