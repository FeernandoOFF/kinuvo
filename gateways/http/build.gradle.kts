// The HTTP gateway (ADR 0053): catalog operations as POSTs and one SSE event stream per SDK instance, through protocol/runtime.
plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    api(projects.protocol.runtime)
    api(libs.ktor.server.core)
    testImplementation(projects.testing.serverTesting)
    testImplementation(projects.client.sdk)
    testImplementation(libs.ktor.server.cio)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json.schema.validator)
}
