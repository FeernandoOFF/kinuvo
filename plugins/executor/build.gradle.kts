// run_code: Scripts in an in-process, memory-limited QuickJS runtime that call the Agent's other tools.
// Multiplatform code so a native Server can add targets that quickjs-kt publishes.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.server.pluginApi)
                implementation(libs.quickjs.kt)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
