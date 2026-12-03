plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

dependencies {
    "commonMainApi"(projects.protocol)
    "commonMainImplementation"(libs.ktor.client.core)
    "commonMainApi"(libs.kotlinx.coroutines.core)
    "commonMainApi"(libs.arrow.core)
    "commonMainImplementation"(libs.arrow.resilience)
    "commonMainImplementation"(libs.kotlin.logging)
    "jvmAndAndroidMainImplementation"(libs.ktor.client.cio)
    "webMainImplementation"(libs.kotlinx.browser)
    "iosMainImplementation"(libs.ktor.client.darwin)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
