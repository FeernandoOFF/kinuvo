plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.server.core)
    "commonMainImplementation"(projects.server.rpc)
    "commonMainApi"(projects.harness.builtin)
    "commonMainImplementation"(projects.harness.remote)
    "commonMainImplementation"(projects.providers.codex)
    "commonMainImplementation"(projects.providers.koog)
    "commonMainImplementation"(projects.plugins.mcp)
    "commonMainImplementation"(projects.plugins.firecrawl)
    "commonMainImplementation"(projects.plugins.ntfy)
    "commonMainImplementation"(projects.plugins.todoist)
    "commonMainImplementation"(projects.plugins.caldav)
    "commonMainImplementation"(projects.plugins.executor)
    "commonMainImplementation"(projects.plugins.anytype)
    "androidMainImplementation"(projects.providers.litert)
    "androidMainImplementation"(projects.plugins.browser)
    "androidMainImplementation"(libs.webkit)
    "commonTestImplementation"(projects.testing.harnessTesting)
    "commonTestImplementation"(projects.client.sdk)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
    "commonTestImplementation"(libs.turbine)
}
