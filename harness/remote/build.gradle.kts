plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(projects.harness.api)
                api(projects.client.sdk)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
