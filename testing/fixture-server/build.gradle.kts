// Test-only: a real WebSocket Server with seeded fixture data, for Maestro device flows. Not part of the `kinuvo` CLI.
plugins {
    id("kinuvo.jvm-lib")
    application
}

application {
    mainClass = "kinuvo.testing.fixture.MainKt"
}

dependencies {
    implementation(projects.testing.serverTesting)
}
