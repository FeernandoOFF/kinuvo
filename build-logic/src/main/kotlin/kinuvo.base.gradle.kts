// Shared by every module: JUnit Platform tests with the temp dir inside the checkout.
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    val tmp = rootProject.layout.buildDirectory.dir("test-tmp")
    doFirst { tmp.get().asFile.mkdirs() }
    systemProperty("java.io.tmpdir", tmp.get().asFile.absolutePath)
}
