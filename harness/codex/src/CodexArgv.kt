package kinuvo.harness.codex

/** The `codex app-server` launch: private stdio only, with unknown config an error. */
data class CodexLaunchOptions(val executable: String = "codex") {
    init {
        require(executable.isNotBlank()) { "Executable is blank" }
    }

    fun argv(): List<String> = listOf(executable, "app-server", "--stdio", "--strict-config")
}
