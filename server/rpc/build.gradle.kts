// The request routes of a Server: one handler per protocol method, calling the services of server/core.
plugins {
    id("kinuvo.kmp-lib")
}

kinuvo { jvm(); android(); ios() }

dependencies {
    "commonMainApi"(projects.server.core)
}
