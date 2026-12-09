// Server plugin SPI: the contracts and pure helpers plugins and providers build on. Koog-free.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.harness.api)
                api(projects.protocol)
                api(libs.kotlinx.serialization.json)
                api(libs.kotlinx.coroutines.core)
                api(libs.kotlinx.datetime)
                api(libs.kotlinx.io.core)
                api(libs.ktor.client.core)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.ktor.client.mock)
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
