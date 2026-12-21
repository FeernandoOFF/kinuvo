package kinuvo.harness.claudecode

/** The `claude` launch: the executable, model and resume are the only free choices; every restriction on tools, settings, MCP and slash commands is fixed. */
data class ClaudeCodeLaunchOptions(
    val executable: String = "claude",
    val permissionMode: ClaudeCodePermissionMode = ClaudeCodePermissionMode.Default,
    val resume: String? = null,
    val model: String? = null,
) {
    init {
        require(executable.isNotBlank()) { "Executable is blank" }
        for ((flag, value) in listOf("resume" to resume, "model" to model)) {
            require(value == null || (value.isNotBlank() && !value.startsWith("-"))) { "Invalid $flag '$value'" }
        }
    }

    fun argv(): List<String> = buildList {
        add(executable)
        addAll(listOf("--output-format", "stream-json", "--verbose", "--input-format", "stream-json", "--permission-prompt-tool=stdio"))
        addAll(listOf("--permission-mode", permissionMode.wire, "--include-partial-messages"))
        addAll(listOf("--tools", EnabledNativeTools.joinToString(",")))
        addAll(listOf("--disallowedTools", DisabledNativeTools.joinToString(",")))
        addAll(listOf("--setting-sources", ""))
        addAll(listOf("--strict-mcp-config", "--mcp-config", EMPTY_MCP_CONFIG, "--disable-slash-commands"))
        model?.let { addAll(listOf("--model", it)) }
        resume?.let { addAll(listOf("--resume", it)) }
    }
}

internal const val EMPTY_MCP_CONFIG = """{"mcpServers":{}}"""

internal val ClaudeCodeEnvironment = mapOf(
    "CLAUDE_CODE_DISABLE_BACKGROUND_TASKS" to "1",
    "CLAUDE_CODE_DISABLE_AGENT_VIEW" to "1",
    "CLAUDE_CODE_DISABLE_AUTO_MEMORY" to "1",
)
