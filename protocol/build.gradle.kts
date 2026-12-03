plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

dependencies {
    "commonMainApi"(libs.kotlinx.serialization.json)
    "commonMainApi"(libs.kotlinx.coroutines.core)
    "jvmTestImplementation"(libs.json.schema.validator)
}
