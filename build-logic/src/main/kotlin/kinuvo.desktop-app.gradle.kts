import org.gradle.jvm.toolchain.JvmVendorSpec

// The desktop app: Compose, Compose Hot Reload and the Nucleus plugin (run, hot reload, packaging).
plugins {
    id("kinuvo.jvm-lib")
    id("kinuvo.compose")
    id("org.jetbrains.compose.hot-reload")
    id("dev.nucleusframework")
}

// Set -Pkinuvo.jbr=true to require a JetBrains Runtime (hot reload and packaging want one; any JDK 25 compiles).
if (providers.gradleProperty("kinuvo.jbr").orNull == "true") {
    kotlin {
        jvmToolchain {
            languageVersion = JavaLanguageVersion.of(25)
            vendor = JvmVendorSpec.JETBRAINS
        }
    }
}
