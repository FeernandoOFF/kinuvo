// OpenAI Responses providers: ChatGPT subscription OAuth and OpenAI API-key access.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.harness.builtin)
                api(projects.server.pluginApi)
                implementation(libs.cryptography.provider.optimal)
                implementation(libs.prompt.executor.openai.client)
                implementation(libs.http.client.ktor)
                implementation(libs.ktor.client.content.negotiation)
                implementation(libs.ktor.client.websockets)
                implementation(libs.ktor.serialization.kotlinx.json)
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
        jvmTest {
            dependencies {
                implementation(projects.testing.serverTesting)
            }
        }
        commonTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.ktor.client.mock)
            }
        }
    }
}
