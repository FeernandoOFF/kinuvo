package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.coroutineContext

import kinuvo.app.settings.openSourceLicenses
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class OpenSourceLicensesTestFixture {
    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    fun catalog(): Map<String, String> {
        var inLibraries = false
        val modules = mutableMapOf<String, String>()
        for (line in File(root, "gradle/libs.versions.toml").readLines()) {
            if (line.startsWith("[")) inLibraries = line == "[libraries]"
            val match = Regex("""^([\w-]+) = \{ module = "([^"]+)"""").find(line)
            if (inLibraries && match != null && !match.groupValues[1].startsWith("plugin-")) modules[match.groupValues[1].replace('-', '.')] = match.groupValues[2]
        }
        return modules
    }

    fun modules() = Regex("""include\(":([^"]+)"\)""").findAll(File(root, "settings.gradle.kts").readText())
        .map { it.groupValues[1].replace(':', '/') }.toList()

    /** The Maven coordinates (group:artifact) a module's build file declares for its main code, tests excluded. */
    fun shipped(module: String, build: String = File(root, "$module/build.gradle.kts").readText()): List<String> {
        val catalog = catalog()
        val coordinates = mutableListOf<String>()
        var sourceSet: String? = null
        var depth = 0
        var sourceSetDepth = 0
        for (line in build.lineSequence()) {
            Regex("""(?:getByName\("(\w+)"\)\.dependencies|\b(\w+(?:Main|Test)))\s*\{""").find(line)?.let {
                sourceSet = it.groupValues[1].ifEmpty { it.groupValues[2] }
                sourceSetDepth = depth + 1
            }
            depth += line.count { it == '{' } - line.count { it == '}' }
            if (depth < sourceSetDepth) sourceSet = null
            val configuration = Regex("""^\s*"?(\w+)"?\(""").find(line)?.groupValues?.get(1) ?: continue
            if ((sourceSet ?: configuration).contains("test", ignoreCase = true)) continue
            Regex("""libs\.([\w.]+)""").findAll(line).forEach { ref -> catalog[ref.groupValues[1]]?.let(coordinates::add) }
        }
        return coordinates
    }
}

val OpenSourceLicensesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { OpenSourceLicensesTestFixture() } asContextForEach {
        test("dependency scopes exclude test libraries") {
            with(it) {
                val build = """
                    commonTest {
                        dependencies {
                            implementation(libs.kotlinx.coroutines.test)
                        }
                    }
                    getByName("jvmAndMobileMain").dependencies {
                        implementation(libs.kotlinx.coroutines.core)
                    }
                    dependencies {
                        testImplementation(libs.ktor.client.mock)
                        implementation(libs.ktor.client.core)
                    }
                """.trimIndent()
                assertEquals(listOf("org.jetbrains.kotlinx:kotlinx-coroutines-core", "io.ktor:ktor-client-core"), shipped("fixture", build))
            }
        }

        test("every direct Maven dependency in a build file has a license entry") {
            with(it) {
                val modules = modules()
                val prefixes = openSourceLicenses.flatMap { it.maven }
                val missing = modules.flatMap { m -> shipped(m).map { "$it (in $m)" to it } }.filter { (_, c) -> prefixes.none { c.startsWith(it) } }.map { it.first }.distinct()
                assertEquals(emptyList(), missing, "Add these to openSourceLicenses in client/app/src/settings/OpenSourceLicenses.kt")
            }
        }

        test("every bundled native library and font has a license entry") {
            with(it) {
                val prefixes = openSourceLicenses.flatMap { it.files }
                val libs = File(root, "apps/android/jniLibs").listFiles { f -> f.isDirectory }.orEmpty().flatMap { it.listFiles().orEmpty().toList() }
                val bundled = (libs + File(root, "client/ui/composeResources/font").listFiles().orEmpty()).map { it.name }.distinct()
                val missing = bundled.filter { name -> prefixes.none { name.startsWith(it) } }
                assertEquals(emptyList(), missing, "Add these file prefixes to openSourceLicenses")
            }
        }

        test("every license has its text") {
            with(it) {
                val texts = File(root, "client/ui/composeResources/files/licenses")
                val missing = openSourceLicenses.flatMap { it.texts.map { id -> id to it.name } }.filter { (id, _) -> !File(texts, "$id.txt").isFile && !id.startsWith("LicenseRef-") }
                assertTrue(missing.isEmpty(), "No text for $missing")
            }
        }
    }
}
