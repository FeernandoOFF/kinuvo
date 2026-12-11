package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import java.io.File
import kotlin.test.assertTrue

// Module roots that hold Kinuvo's own Gradle modules (see settings.gradle.kts); `relay/push` is a
// separate TypeScript worker and build-logic is Gradle plugin code, so neither is in scope here.
private val MODULE_ROOTS = listOf("apps", "client", "gateways", "harness", "libs", "plugins", "protocol", "providers", "server", "testing")

// Production code may reach the real clock or a real dispatcher only here, as the default value
// wired at the composition root; everywhere else receives time and dispatch through DI.
private val PRODUCTION_ALLOW_LIST = setOf(
    "server/core/src/RuntimeDependencies.kt",
    "server/core/src/ServerInstallation.kt",
    "server/embedded/src/EmbeddedServerHost.kt",
    "libs/sources/src/SystemSources.kt",
    "libs/sources/src@ios/SystemIo.kt",
    "libs/sources/src@jvmAndAndroid/SystemIo.kt",
    "libs/sources/src@web/SystemIo.kt",
)

private val PRODUCTION_TOKENS = listOf("Clock.System", "Dispatchers.Default", "Dispatchers.IO", "Dispatchers.Main", "Dispatchers.Unconfined")

private val BASELINE_FILE = "testing/server-testing/test/determinism-baseline.txt"

// This rule's own source mentions the tokens it looks for as plain strings, which would otherwise
// match itself.
private val SELF_PATH = "testing/server-testing/test/DeterminismTest.kt"

private data class Violation(val path: String, val token: String) {
    val key get() = "$path#$token"
}

private class DeterminismTestFixture {
    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    // Explicit paths avoid project discovery, which expects .git to be a directory.
    private fun moduleDirs(matches: (String) -> Boolean) = MODULE_ROOTS
        .map { File(root, it) }
        .filter { it.isDirectory }
        .flatMap { moduleRoot ->
            moduleRoot.walkTopDown()
                .onEnter { it.name != "build" && !it.name.startsWith(".") }
                .filter { it.isDirectory && matches(it.name) }
                .toList()
        }

    fun productionSources(): List<KoFileDeclaration> = moduleDirs { it == "src" || it.startsWith("src@") }
        .flatMap { Konsist.scopeFromExternalDirectory(it.absolutePath).files.asSequence() }.toList()

    // `test-support` is merged into every module's test source set by the testBalloon convention plugin.
    fun testSources(): List<KoFileDeclaration> = moduleDirs { it == "test" || it.startsWith("test@") || it == "test-support" }
        .flatMap { Konsist.scopeFromExternalDirectory(it.absolutePath).files.asSequence() }.toList()

    fun relativePath(file: KoFileDeclaration) = file.path.removePrefix(root.absolutePath + File.separator).replace(File.separatorChar, '/')

    fun baseline(): Set<String> {
        val file = File(root, BASELINE_FILE)
        return if (file.isFile) file.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet() else emptySet()
    }

    // The annotation is detected file-wide: a @RealTime on any function or class, or @file:RealTime,
    // exempts the whole file. Konsist gives us no line numbers to correlate it to a single call site.
    private fun isRealTime(file: KoFileDeclaration) =
        file.hasAnnotationWithName("RealTime") ||
            file.classes().any { it.hasAnnotationWithName("RealTime") } ||
            file.functions().any { it.hasAnnotationWithName("RealTime") }

    fun productionViolations(): List<Violation> = productionSources().flatMap { file ->
        val path = relativePath(file)
        if (path in PRODUCTION_ALLOW_LIST) return@flatMap emptyList()
        PRODUCTION_TOKENS.filter { it in file.text }.map { Violation(path, it) }
    }

    fun testViolations(): List<Violation> = testSources().flatMap { file ->
        if (isRealTime(file)) return@flatMap emptyList()
        val path = relativePath(file)
        if (path == SELF_PATH) return@flatMap emptyList()
        val violations = mutableListOf<Violation>()

        if ("Thread.sleep(" in file.text) violations += Violation(path, "Thread.sleep")
        if ("Dispatchers.Default" in file.text) violations += Violation(path, "Dispatchers.Default")
        if ("Dispatchers.IO" in file.text) violations += Violation(path, "Dispatchers.IO")

        val importNames = file.imports.map { it.name }
        if ("java.net.ServerSocket(" in file.text || ("java.net.ServerSocket" in importNames && "ServerSocket(" in file.text)) {
            violations += Violation(path, "ServerSocket")
        }
        if ("java.net.Socket(" in file.text || ("java.net.Socket" in importNames && Regex("""(?<!Server)\bSocket\(""").containsMatchIn(file.text))) {
            violations += Violation(path, "Socket")
        }

        // `delay(` is fine under TestBalloon's virtual-time test scope; detected only as a file-wide
        // heuristic (a `testScope(true)` test config anywhere in the file), not per call site. A file
        // that mixes a virtual-time delay with a real, wall-clock delay elsewhere will read as clean.
        if ("delay(" in file.text && "testScope(true)" !in file.text) violations += Violation(path, "delay")

        violations
    }
}

val DeterminismTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { DeterminismTestFixture() } asContextForEach {
        test("production code injects the clock and dispatchers") {
            with(it) {
                val baseline = baseline()
                val violations = productionViolations()
                val keys = violations.map { violation -> violation.key }.toSet()

                val newViolations = keys - baseline

                assertTrue(
                    newViolations.isEmpty(),
                    "New non-deterministic production code:\n${newViolations.sorted().joinToString("\n")}\n" +
                        "Inject the clock/dispatcher instead of calling it directly, or, for a real composition-root " +
                        "default, add the file to PRODUCTION_ALLOW_LIST in DeterminismTest.kt.",
                )
            }
        }

        test("test code runs in virtual time") {
            with(it) {
                val baseline = baseline()
                val violations = testViolations()
                val keys = violations.map { violation -> violation.key }.toSet()

                val newViolations = keys - baseline
                assertTrue(
                    newViolations.isEmpty(),
                    "New non-deterministic test code:\n${newViolations.sorted().joinToString("\n")}\n" +
                        "Drive time virtually (TestBalloon's `testScope(true)` + `it.testScope`), wait on events or " +
                        "state instead of delay()/Thread.sleep(), and use a fake instead of a real socket. If this " +
                        "test genuinely needs real time, threads or a socket, annotate it (or its class or file) " +
                        "with @RealTime from kinuvo.testing. Never add new entries to $BASELINE_FILE.",
                )
            }
        }

        test("baseline only shrinks") {
            with(it) {
                val baseline = baseline()
                val current = (productionViolations() + testViolations()).map { violation -> violation.key }.toSet()
                val stale = baseline - current
                assertTrue(
                    stale.isEmpty(),
                    "These $BASELINE_FILE entries no longer occur; remove them (the baseline only shrinks):\n" +
                        stale.sorted().joinToString("\n"),
                )
            }
        }
    }
}
