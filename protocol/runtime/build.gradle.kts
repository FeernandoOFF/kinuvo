// The invocation contract between gateways and a Server (ADR 0051): invoke an operation or open a view with an opaque credential.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios(); web() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.protocol)
                api(libs.kotlinx.coroutines.core)
            }
        }
    }
}
