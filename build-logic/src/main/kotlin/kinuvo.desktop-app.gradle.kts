import org.gradle.jvm.toolchain.JvmVendorSpec

// The desktop app: Compose, Compose Hot Reload and the Nucleus plugin (run, hot reload, packaging).
plugins {
    id("kinuvo.jvm-lib")
    id("kinuvo.compose")
    id("org.jetbrains.compose.hot-reload")
    id("dev.nucleusframework")
}

kotlin {
    jvmToolchain {
        languageVersion = JavaLanguageVersion.of(25)
        vendor = JvmVendorSpec.JETBRAINS
    }
}
