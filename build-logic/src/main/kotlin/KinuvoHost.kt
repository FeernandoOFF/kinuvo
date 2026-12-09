/** This machine's OS and architecture as release and Compose artifacts name them. */
val hostOs: String
    get() = System.getProperty("os.name").lowercase().let {
        when {
            it.startsWith("mac") -> "macos"
            it.startsWith("linux") -> "linux"
            it.startsWith("windows") -> "windows"
            else -> error("Unsupported OS: $it")
        }
    }

val hostArch: String
    get() = when (val arch = System.getProperty("os.arch").lowercase()) {
        "aarch64", "arm64" -> "arm64"
        "amd64", "x86_64" -> "x64"
        else -> error("Unsupported architecture: $arch")
    }

val hostPlatform: String get() = "$hostOs-$hostArch"

/** The Compose Desktop runtime for this machine. */
fun composeDesktopRuntime(version: String) = "org.jetbrains.compose.desktop:desktop-jvm-$hostPlatform:$version"
