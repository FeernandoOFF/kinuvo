plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(projects.harness.api)
                implementation(libs.acp)
            }
        }
        jvmTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
                implementation(libs.slf4j.api)
            }
        }
    }
}
