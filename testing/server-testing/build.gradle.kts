plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    api(projects.server.core)
    implementation(projects.server.rpc)
    api(projects.testing.harnessTesting)
    api(projects.client.sdk)
    implementation(projects.harness.remote)
    testImplementation(projects.harness.acp)
    testImplementation(libs.konsist)
    testImplementation(libs.json.schema.validator)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)
}
