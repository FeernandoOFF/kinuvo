plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.protocol)
    "commonMainApi"(libs.kotlinx.io.core)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
