plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(libs.kotlinx.serialization.json)
                api(libs.kotlinx.coroutines.core)
            }
        }
        jvmTest {
            dependencies {
                implementation(libs.json.schema.validator)
            }
        }
    }
}
