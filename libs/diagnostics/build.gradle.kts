// Rotating redacted log files, crash files and the bundle people share when they hit a problem. A leaf library: it depends on no other Kinuvo module.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(libs.kotlinx.serialization.json)
                api(libs.kotlinx.io.core)
                implementation(libs.kotlin.logging)
                implementation(libs.stately.concurrency)
            }
        }
        jvmMain {
            dependencies {
                implementation(libs.logback.classic)
            }
        }
    }
}
