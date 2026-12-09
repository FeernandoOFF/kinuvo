// Native Tailcat binding over TailPocket (FFM on the JVM, JNI on Android, a Swift-installed entry point on iOS): adapter for the Server and client Tailcat ports. Only app shells depend on it.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                implementation(projects.protocol)
                implementation(projects.client.sdk)
                implementation(projects.server.pluginApi)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.stately.concurrent.collections)
            }
        }
        commonTest {
            dependencies {
                implementation(libs.kotlinx.coroutines.test)
            }
        }
        jvmTest {
            dependencies {
                implementation(projects.testing.serverTesting)
            }
        }
    }
}
