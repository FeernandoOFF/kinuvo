// The built-in harness: Koog agent loop, model building, compaction and the native execution session.
// Standalone: depends on protocol and the execution contracts only, never on Server modules.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.harness.api)
                api(projects.protocol)
                implementation(libs.stately.concurrent.collections)
                api(libs.agents.tools)
                api(libs.agents.core)
                api(libs.prompt.executor.model)
                api(libs.prompt.executor.clients)
                api(libs.prompt.model)
                api(libs.prompt.llm)
                api(libs.kotlinx.serialization.json)
                api(libs.kotlinx.coroutines.core)
                api(libs.kotlinx.datetime)
                api(libs.kotlinx.io.core)
                api(libs.ktor.client.core)
                api(libs.kotlin.logging)
            }
        }
        getByName("jvmAndAndroidMain").dependencies {
            implementation(libs.agents.features.opentelemetry)
            implementation(libs.opentelemetry.exporter.logging.otlp)
        }
        commonTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
                implementation(libs.ktor.client.mock)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
