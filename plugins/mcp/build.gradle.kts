// MCP servers (stdio, streamable HTTP) exposed as Agent tools.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.server.pluginApi)
                implementation(libs.kotlin.logging)
                implementation(libs.kotlin.sdk.client)
                implementation(libs.ktor.client.auth)
                implementation(libs.stately.concurrent.collections)
            }
        }
        jvmMain {
            dependencies {
                implementation(libs.ktor.client.java)
            }
        }
        getByName("androidMain").dependencies {
            implementation(libs.ktor.client.okhttp)
        }
        iosMain {
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        jvmTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
            }
        }
    }
}
