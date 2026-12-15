// The `kinuvo` command: runs the Server (`serve`, the default) and manages a Server's Agents, Routines, Skills, MCP
// servers, Knowledge and Tasks through the protocol.
plugins {
    id("kinuvo.jvm-lib")
    id("kinuvo.boot-jar")
    id("kinuvo.litert-on-demand")
    id("kinuvo.server-packaging")
    application
}

application {
    mainClass = "kinuvo.cli.MainKt"
}

tasks.named<JavaExec>("run") {
    workingDir = rootDir
    standardInput = System.`in`
}

dependencies {
    implementation(projects.gateways.acpAgent)
    implementation(projects.server.jvm)
    implementation(projects.libs.diagnostics)
    implementation(projects.libs.tailcat)
    implementation(projects.plugins.cua)
    implementation(projects.client.sdk)
    implementation(libs.clikt.core)
    implementation(libs.zxing.core)
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.io.core)
    testImplementation(projects.testing.harnessTesting)
    testImplementation(projects.providers.codex)
    testImplementation(libs.acp)
}

abstract class TestClasspathArgumentProvider : CommandLineArgumentProvider {
    @get:Classpath
    abstract val classpath: ConfigurableFileCollection

    override fun asArguments() = listOf("-Dkinuvo.test.classpath=${classpath.asPath}")
}

val testClasspathArguments = objects.newInstance<TestClasspathArgumentProvider>().apply {
    classpath.from(sourceSets.test.get().runtimeClasspath)
}
tasks.test { jvmArgumentProviders.add(testClasspathArguments) }
