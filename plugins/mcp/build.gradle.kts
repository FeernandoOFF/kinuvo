// MCP servers (stdio, streamable HTTP) exposed as Agent tools.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.server.pluginApi)
    "commonMainImplementation"(libs.kotlin.logging)
    "commonMainImplementation"(libs.kotlin.sdk.client)
    "commonMainImplementation"(libs.ktor.client.auth)
    "commonMainImplementation"(libs.stately.concurrent.collections)
    "jvmMainImplementation"(libs.ktor.client.java)
    "androidMainImplementation"(libs.ktor.client.okhttp)
    "iosMainImplementation"(libs.ktor.client.darwin)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
    "jvmTestImplementation"(projects.testing.harnessTesting)
}
