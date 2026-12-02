plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.server.pluginApi)
    "jvmMainImplementation"(libs.ktor.client.java)
    "androidMainImplementation"(libs.ktor.client.okhttp)
    "iosMainImplementation"(libs.ktor.client.darwin)
    "commonTestImplementation"(libs.kaml)
    "commonTestImplementation"(libs.ktor.client.mock)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
