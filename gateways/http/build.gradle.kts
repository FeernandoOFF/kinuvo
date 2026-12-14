// The HTTP gateway (ADR 0053): catalog operations and SSE through protocol/runtime.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.protocol.runtime)
                api(libs.ktor.server.core)
                implementation(libs.stately.concurrent.collections)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        jvmTest {
            dependencies {
                implementation(projects.testing.serverTesting)
                implementation(projects.client.sdk)
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.client.cio)
                implementation(libs.json.schema.validator)
            }
        }
    }
}
