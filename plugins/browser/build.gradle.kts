plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

dependencies {
    "commonMainApi"(projects.server.pluginApi)
    "jvmMainImplementation"(libs.kdriver.core)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
    "jvmTestImplementation"(projects.testing.harnessTesting)
}
