// On-device models through LiteRT-LM, downloaded and run by the Server.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

dependencies {
    "commonMainApi"(projects.harness.builtin)
    "commonMainApi"(projects.server.pluginApi)
    "commonMainImplementation"(libs.prompt.executor.openai.client)
    "jvmMainImplementation"(libs.litertlm.jvm)
    "androidMainImplementation"(libs.litertlm.android)
    "commonTestImplementation"(projects.testing.harnessTesting)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
