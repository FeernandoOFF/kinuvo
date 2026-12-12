// The server's sources of non-determinism (clock, time zone, ids, randomness, dispatchers), gathered
// behind one injectable type. A leaf library: it depends on no other Kinuvo module.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(libs.kotlinx.datetime)
                api(libs.kotlinx.coroutines.core)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
    }
}
