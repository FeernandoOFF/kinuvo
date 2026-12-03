// CalDAV task lists (VTODO: Nextcloud, Fastmail, Radicale…) as a task provider; set up in Settings → Tasks.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.server.pluginApi)
    "commonMainImplementation"(libs.kotlin.logging)
    "commonTestImplementation"(libs.ktor.client.mock)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
