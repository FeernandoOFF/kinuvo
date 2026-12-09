plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.harness.builtin)
                api(projects.server.pluginApi)
            }
        }
        commonTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
