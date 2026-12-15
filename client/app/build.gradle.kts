plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.client.sdk)
                implementation(projects.libs.sources)
                api(libs.jetbrains.markdown)
                implementation(libs.a2ui.core)
                api(libs.lifecycle.viewmodel)
                implementation(libs.kotlinx.datetime)
                implementation(libs.ktor.http)
                implementation(libs.kstore)
                api(libs.koin.core)
                implementation(libs.koin.core.viewmodel)
                implementation(libs.kotlin.logging)
            }
        }
        getByName("jvmAndMobileMain").dependencies {
            implementation(libs.kstore.file)
        }
        getByName("webMain").dependencies {
            implementation(libs.kstore.storage)
            implementation(libs.kotlinx.browser)
        }
        jvmTest {
            dependencies {
                implementation(projects.testing.harnessTesting)
                implementation(projects.testing.serverTesting)
                implementation(libs.kotlinx.coroutines.swing)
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
