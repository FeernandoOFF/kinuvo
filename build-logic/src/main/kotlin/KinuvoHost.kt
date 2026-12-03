import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform

/** This machine's OS and architecture as the release artifacts and Compose artifacts name them, e.g. `macos-arm64`. */
val hostPlatform: String
    get() {
        val os = DefaultNativePlatform.getCurrentOperatingSystem()
        val name = if (os.isMacOsX) "macos" else if (os.isLinux) "linux" else "windows"
        return "$name-${if (DefaultNativePlatform.getCurrentArchitecture().isArm64) "arm64" else "x64"}"
    }

/** The Compose Desktop runtime for this machine (what `compose.desktop.currentOs` used to select). */
fun composeDesktopRuntime(version: String) = "org.jetbrains.compose.desktop:desktop-jvm-$hostPlatform:$version"
