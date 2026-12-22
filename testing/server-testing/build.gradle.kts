plugins {
    id("kinuvo.jvm-lib")
}

dependencies {
    api(projects.server.core)
    implementation(projects.server.rpc)
    implementation(projects.gateways.http)
    api(projects.testing.harnessTesting)
    api(projects.client.sdk)
    implementation(projects.harness.remote)
    implementation(projects.server.remote)
    testImplementation(projects.harness.acp)
    testImplementation(projects.harness.claudeCode)
    testImplementation(projects.harness.codex)
    testImplementation(projects.gateways.kinuvoMcp)
    testImplementation(libs.konsist)
    testImplementation(libs.json.schema.validator)
    testImplementation(libs.turbine)
    testImplementation(libs.kotlinx.coroutines.test)
}

// ArchitectureTest and DeterminismTest read source files directly from every module with
// Konsist.scopeFromExternalDirectory(), which Gradle otherwise can't see: declare those files (and
// the determinism baseline) as test inputs so edits to them aren't masked by a cached test result.
tasks.test {
    val moduleRoots = listOf("apps", "client", "gateways", "harness", "libs", "plugins", "protocol", "providers", "server", "testing")
    inputs.files(fileTree(rootProject.rootDir) {
        moduleRoots.forEach { include("$it/**/*.kt") }
        exclude("**/build/**")
    }).withPropertyName("architectureAndDeterminismSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file(file("test/determinism-baseline.txt")).withPropertyName("determinismBaseline").withPathSensitivity(PathSensitivity.RELATIVE)
}
