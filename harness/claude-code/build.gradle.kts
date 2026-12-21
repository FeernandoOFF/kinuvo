plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(projects.harness.api)
                implementation(projects.protocol)
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
