plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    implementation(projects.server.core)
    implementation(libs.ktor.server.cio)
    testImplementation(projects.testing.serverTesting)
    testImplementation(projects.harness.acp)
}
