// OpenAI Responses providers: ChatGPT subscription OAuth and OpenAI API-key access.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.harness.builtin)
    "commonMainApi"(projects.server.pluginApi)
    "commonMainImplementation"(libs.cryptography.provider.optimal)
    "commonMainImplementation"(libs.prompt.executor.openai.client)
    "commonMainImplementation"(libs.http.client.ktor)
    "commonMainImplementation"(libs.ktor.client.content.negotiation)
    "commonMainImplementation"(libs.ktor.client.websockets)
    "commonMainImplementation"(libs.ktor.serialization.kotlinx.json)
    "jvmMainImplementation"(libs.ktor.client.java)
    "androidMainImplementation"(libs.ktor.client.okhttp)
    "iosMainImplementation"(libs.ktor.client.darwin)
    "jvmTestImplementation"(projects.testing.serverTesting)
    "commonTestImplementation"(projects.testing.harnessTesting)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
    "commonTestImplementation"(libs.ktor.client.mock)
}
