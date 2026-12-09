// On-device models through LiteRT-LM, downloaded and run by the Server.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.harness.builtin)
                api(projects.server.pluginApi)
                implementation(libs.prompt.executor.openai.client)
            }
        }
        jvmMain {
            dependencies {
                implementation(libs.litertlm.jvm)
            }
        }
        getByName("androidMain").dependencies {
            implementation(libs.litertlm.android)
        }
        commonTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
