// The request routes of a Server: one handler per protocol method, calling the services of server/core.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

kotlin {
    sourceSets {
        commonMain {
            dependencies {
                api(projects.server.core)
            }
        }
    }
}
