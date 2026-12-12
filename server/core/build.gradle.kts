plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.harness.api)
                api(projects.server.pluginApi)
                api(projects.server.storage)
                api(projects.protocol.runtime)
                api(libs.arrow.core)
                implementation(libs.kotlinx.datetime)
                implementation(libs.ktor.client.core)
                implementation(libs.kotlin.logging)
                implementation(libs.kaml)
                implementation(libs.stately.concurrency)
                implementation(libs.a2ui.core)
                implementation(libs.stately.concurrent.collections)
                implementation(libs.ktor.server.cio)
                implementation(libs.ktor.server.websockets)
            }
        }
        getByName("jvmAndAndroidMain").dependencies {
            implementation(libs.okhttp)
            implementation(libs.ktor.client.cio)
        }
        iosMain {
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
        jvmTest {
            dependencies {
                implementation(projects.testing.serverTesting)
            }
        }
        commonTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
                implementation(projects.server.rpc)
                implementation(projects.client.sdk)
                implementation(projects.client.app)
                implementation(libs.ktor.client.mock)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
