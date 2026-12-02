// run_code: Scripts in an in-process, memory-limited QuickJS runtime that call the Agent's other tools.
// Multiplatform code so a native Server can add targets that quickjs-kt publishes.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.server.pluginApi)
    "commonMainImplementation"(libs.quickjs.kt)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
