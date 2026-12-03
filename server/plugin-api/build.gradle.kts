// Server plugin SPI: the contracts and pure helpers plugins and providers build on. Koog-free.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.harness.api)
    "commonMainApi"(projects.protocol)
    "commonMainApi"(libs.kotlinx.serialization.json)
    "commonMainApi"(libs.kotlinx.coroutines.core)
    "commonMainApi"(libs.kotlinx.datetime)
    "commonMainApi"(libs.kotlinx.io.core)
    "commonMainApi"(libs.ktor.client.core)
    "commonTestImplementation"(libs.ktor.client.mock)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
    "jvmTestImplementation"(projects.testing.harnessTesting)
}
