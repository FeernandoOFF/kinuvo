plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.server.pluginApi)
            }
        }
        jvmMain {
            dependencies {
                implementation(libs.kdriver.core)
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
