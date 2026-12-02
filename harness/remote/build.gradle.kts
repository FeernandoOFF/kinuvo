plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainImplementation"(projects.harness.api)
    "commonMainApi"(projects.client.sdk)
    "commonTestImplementation"(libs.kotlinx.coroutines.test)
}
