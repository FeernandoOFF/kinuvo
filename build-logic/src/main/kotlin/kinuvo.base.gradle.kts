// Shared by every module: JUnit Platform tests with the temp dir inside the checkout.
tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    val tmp = rootProject.layout.buildDirectory.dir("test-tmp")
    doFirst { tmp.get().asFile.mkdirs() }
    // -Pkinuvo.test.exclude=pkg.ClassA,pkg.ClassB skips whole test classes (Gradle's --tests can only include).
    providers.gradleProperty("kinuvo.test.exclude").orNull?.split(',')?.forEach { filter.excludeTestsMatching(it) }
    systemProperty("java.io.tmpdir", tmp.get().asFile.absolutePath)
}
