plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.protocol)
                api(projects.protocol.runtime)
                implementation(projects.libs.sources)
                implementation(libs.ktor.client.core)
                api(libs.kotlinx.coroutines.core)
                api(libs.arrow.core)
                implementation(libs.arrow.resilience)
                implementation(libs.kotlin.logging)
            }
        }
        getByName("jvmAndAndroidMain").dependencies {
            implementation(libs.ktor.client.cio)
        }
        getByName("webMain").dependencies {
            implementation(libs.kotlinx.browser)
        }
        iosMain {
            dependencies {
                implementation(libs.ktor.client.darwin)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.ktor.client.mock)
            }
        }
    }
}
