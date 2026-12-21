package kinuvo.harness.claudecode

/** Launch flags for the `claude` CLI; the stdio permission prompt tool is always on and bypass modes cannot be requested. */
data class ClaudeCodeLaunchOptions(
    val executable: String = "claude",
    val permissionMode: ClaudeCodePermissionMode = ClaudeCodePermissionMode.Default,
    val resume: String? = null,
    val model: String? = null,
    val includePartialMessages: Boolean = false,
    val tools: List<String>? = null,
    val allowedTools: List<String> = emptyList(),
    val disallowedTools: List<String> = emptyList(),
    val mcpConfig: String? = null,
    val settingSources: List<String>? = null,
) {
    init {
        require(executable.isNotBlank()) { "Executable is blank" }
        for ((flag, value) in listOf("resume" to resume, "model" to model, "mcpConfig" to mcpConfig)) {
            require(value == null || (value.isNotBlank() && !value.startsWith("-"))) { "Invalid $flag '$value'" }
        }
        for (entry in (tools.orEmpty() + allowedTools + disallowedTools + settingSources.orEmpty())) {
            require(entry.isNotBlank() && !entry.startsWith("-") && ',' !in entry) { "Invalid list entry '$entry'" }
        }
    }

    fun argv(): List<String> = buildList {
        add(executable)
        addAll(listOf("--output-format", "stream-json", "--verbose", "--input-format", "stream-json", "--permission-prompt-tool=stdio"))
        addAll(listOf("--permission-mode", permissionMode.wire))
        resume?.let { addAll(listOf("--resume", it)) }
        model?.let { addAll(listOf("--model", it)) }
        if (includePartialMessages) add("--include-partial-messages")
        tools?.let { addAll(listOf("--tools", it.joinToString(","))) }
        if (allowedTools.isNotEmpty()) addAll(listOf("--allowedTools", allowedTools.joinToString(",")))
        if (disallowedTools.isNotEmpty()) addAll(listOf("--disallowedTools", disallowedTools.joinToString(",")))
        mcpConfig?.let { addAll(listOf("--mcp-config", it, "--strict-mcp-config")) }
        settingSources?.let { addAll(listOf("--setting-sources", it.joinToString(","))) }
    }
}
