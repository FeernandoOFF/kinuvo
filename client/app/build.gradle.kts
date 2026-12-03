plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

dependencies {
    "commonMainApi"(projects.client.sdk)
    "commonMainApi"(libs.jetbrains.markdown)
    "commonMainImplementation"(libs.a2ui.core)
    "commonMainApi"(libs.lifecycle.viewmodel)
    "commonMainImplementation"(libs.kotlinx.datetime)
    "commonMainImplementation"(libs.ktor.http)
    "commonMainImplementation"(libs.kstore)
    "commonMainApi"(libs.koin.core)
    "commonMainImplementation"(libs.koin.core.viewmodel)
    "commonMainImplementation"(libs.kotlin.logging)
    "jvmAndMobileMainImplementation"(libs.kstore.file)
    "webMainImplementation"(libs.kstore.storage)
    "webMainImplementation"(libs.kotlinx.browser)
    "jvmTestImplementation"(projects.testing.harnessTesting)
    "jvmTestImplementation"(projects.testing.serverTesting)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
