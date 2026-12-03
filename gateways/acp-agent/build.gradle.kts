// Serves a Kinuvo Agent as an ACP agent over stdio. A client of a running Server, not a harness.
plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    implementation(projects.harness.api)
    implementation(projects.client.sdk)
    implementation(libs.acp)
}
