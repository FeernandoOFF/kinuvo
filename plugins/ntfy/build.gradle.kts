// ntfy (ntfy.sh or self-hosted) for notifications; set up in config.yaml (Settings → Notifications).
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.server.pluginApi)
    "commonTestImplementation"(libs.ktor.client.mock)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
