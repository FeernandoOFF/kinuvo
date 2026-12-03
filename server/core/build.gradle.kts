plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.harness.api)
    "commonMainApi"(projects.server.pluginApi)
    "commonMainApi"(libs.arrow.core)
    "commonMainImplementation"(libs.kotlinx.datetime)
    "commonMainImplementation"(libs.ktor.client.core)
    "commonMainImplementation"(libs.kotlin.logging)
    "commonMainImplementation"(libs.kaml)
    "commonMainImplementation"(libs.stately.concurrency)
    "commonMainImplementation"(libs.a2ui.core)
    "commonMainImplementation"(libs.stately.concurrent.collections)
    "commonMainImplementation"(libs.ktor.server.cio)
    "commonMainImplementation"(libs.ktor.server.websockets)
    "jvmAndAndroidMainImplementation"(libs.okhttp)
    "jvmAndAndroidMainImplementation"(libs.ktor.client.cio)
    "iosMainImplementation"(libs.ktor.client.darwin)
    "jvmTestImplementation"(projects.testing.serverTesting)
    "commonTestImplementation"(projects.testing.harnessTesting)
    "commonTestImplementation"(projects.server.rpc)
    "commonTestImplementation"(projects.client.sdk)
    "commonTestImplementation"(projects.client.app)
    "commonTestImplementation"(libs.ktor.client.mock)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
