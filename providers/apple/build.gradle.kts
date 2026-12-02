plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); ios() }

dependencies {
    "commonMainApi"(projects.harness.builtin)
    "commonMainApi"(projects.server.pluginApi)
    "commonTestImplementation"(projects.testing.harnessTesting)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
