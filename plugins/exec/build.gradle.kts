// Exec backends (host, container, ssh) and the shell/file tools.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

dependencies {
    "commonMainApi"(projects.server.pluginApi)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
    "jvmTestImplementation"(projects.testing.harnessTesting)
}
