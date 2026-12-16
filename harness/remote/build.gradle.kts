plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(projects.harness.api)
                api(projects.server.pluginApi)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
