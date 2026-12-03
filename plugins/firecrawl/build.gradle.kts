// Firecrawl for web_search, and for web_fetch as Markdown; set up in config.yaml (Settings → Web search).
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.server.pluginApi)
    "commonTestImplementation"(libs.ktor.client.mock)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
