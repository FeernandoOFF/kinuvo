// Shared by every module: JUnit Platform tests with the temp dir inside the checkout.
tasks.withType<Test>().configureEach {
    useJUnitPlatform { includeEngines("de.infix.testBalloon") }
    // Skiko, QuickJS and the native speech libraries load native code.
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    val tmp = rootProject.layout.buildDirectory.dir("test-tmp")
    doFirst { tmp.get().asFile.mkdirs() }
    // -Pkinuvo.test.exclude=pkg.ClassA,pkg.ClassB skips whole test classes (Gradle's --tests can only include).
    providers.gradleProperty("kinuvo.test.exclude").orNull?.split(',')?.forEach { filter.excludeTestsMatching(it) }
    systemProperty("java.io.tmpdir", tmp.get().asFile.absolutePath)
    // -Pkinuvo.screens.record=true rewrites client/ui's screenshot goldens instead of comparing against them.
    systemProperty("kinuvo.screens.record", providers.gradleProperty("kinuvo.screens.record").orElse("false").get())
}

// Transitive kotlinx-serialization artifacts (kstore's json-io) must match the catalog's, or Kotlin/Native fails to link them at runtime.
val serialization = extensions.getByType<VersionCatalogsExtension>().named("libs").findVersion("kotlinx-serialization").get().requiredVersion
configurations.configureEach {
    resolutionStrategy.eachDependency {
        if (requested.group == "org.jetbrains.kotlinx" && requested.name.startsWith("kotlinx-serialization-")) useVersion(serialization)
    }
}

// Modules share folder names (harness/codex, providers/codex), and packaged apps hold every jar in one folder.
val modulePath = path.removePrefix(":").replace(':', '-')
tasks.withType<Jar>().configureEach { archiveBaseName = modulePath }
