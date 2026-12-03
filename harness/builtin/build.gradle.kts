// The built-in harness: Koog agent loop, model building, compaction and the native execution session.
// Standalone: depends on protocol and the execution contracts only, never on Server modules.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.harness.api)
    "commonMainApi"(projects.protocol)
    "commonMainImplementation"(libs.stately.concurrent.collections)
    "commonMainApi"(libs.agents.tools)
    "commonMainApi"(libs.agents.core)
    "commonMainApi"(libs.prompt.executor.model)
    "commonMainApi"(libs.prompt.executor.clients)
    "commonMainApi"(libs.prompt.model)
    "commonMainApi"(libs.prompt.llm)
    "commonMainApi"(libs.kotlinx.serialization.json)
    "commonMainApi"(libs.kotlinx.coroutines.core)
    "commonMainApi"(libs.kotlinx.datetime)
    "commonMainApi"(libs.kotlinx.io.core)
    "commonMainApi"(libs.ktor.client.core)
    "commonMainApi"(libs.kotlin.logging)
    "jvmAndAndroidMainImplementation"(libs.agents.features.opentelemetry)
    "jvmAndAndroidMainImplementation"(libs.opentelemetry.exporter.logging.otlp)
    "commonTestImplementation"(projects.testing.harnessTesting)
    "commonTestImplementation"(libs.ktor.client.mock)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
