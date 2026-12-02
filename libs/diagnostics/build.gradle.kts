// Rotating redacted log files, crash files and the bundle people share when they hit a problem. A leaf library: it depends on no other Kinuvo module.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainImplementation"(libs.kotlinx.serialization.json)
    "commonMainApi"(libs.kotlinx.io.core)
    "commonMainImplementation"(libs.kotlin.logging)
    "commonMainImplementation"(libs.stately.concurrency)
    "jvmMainImplementation"(libs.logback.classic)
}
