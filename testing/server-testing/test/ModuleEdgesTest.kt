package kinuvo.testing.server

import kinuvo.testing.server.ModuleEdgesTestFixture.Edge
import kinuvo.testing.server.ModuleEdgesTestFixture.Rule

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Enforces the module layering of docs/adr/archive/0029-module-layering-and-standalone-harness.md. */
private class ModuleEdgesTestFixture {
    data class Edge(val from: String, val to: String, val test: Boolean) {
        override fun toString() = "$from -> $to" + if (test) " [test]" else ""
    }

    /** A module matching [from] may depend on modules matching [to]; test-dependencies may also reach [testTo]. A pattern ending in a slash and star matches every module under that directory. */
    class Rule(val from: String, val to: List<String>, val testTo: List<String> = emptyList())

    val hostTo = listOf("client/sdk", "server/*", "harness/*", "providers/*", "plugins/*", "gateways/*", "protocol", "protocol/runtime")
    val harnessTests = listOf("testing/*")
    val serverTests = listOf("testing/*", "client/*", "protocol", "protocol/runtime")

    val rules = listOf(
        Rule("protocol", emptyList(), harnessTests),
        Rule("protocol/runtime", listOf("protocol"), harnessTests),
        Rule("client/*", listOf("protocol", "protocol/runtime", "client/*", "libs/diagnostics", "libs/sources"), harnessTests),
        Rule("harness/api", listOf("protocol", "libs/sources"), harnessTests),
        Rule("harness/builtin", listOf("harness/api", "protocol"), harnessTests),
        Rule("harness/acp", listOf("harness/api", "protocol"), harnessTests),
        Rule("harness/claude-code", listOf("harness/api", "protocol"), harnessTests),
        Rule("harness/codex", listOf("harness/api", "protocol"), harnessTests),
        Rule("harness/remote", listOf("harness/api", "protocol", "server/plugin-api"), serverTests),
        Rule("server/plugin-api", listOf("harness/api", "protocol"), serverTests),
        Rule("server/storage", listOf("protocol"), serverTests),
        // server/core binds the route table to protocol/runtime until server/host exists (ADR 0051, step 5).
        Rule("server/core", listOf("server/plugin-api", "server/storage", "harness/api", "protocol", "protocol/runtime"), serverTests + "server/rpc"),
        Rule("server/rpc", listOf("server/core", "server/plugin-api", "harness/api", "protocol", "protocol/runtime"), serverTests),
        Rule("providers/*", listOf("harness/builtin", "harness/api", "server/plugin-api", "protocol"), serverTests),
        Rule("plugins/*", listOf("server/plugin-api", "protocol"), serverTests),
        Rule("gateways/kinuvo-mcp", listOf("server/core", "harness/api", "protocol"), serverTests + "harness/acp"),
        Rule("gateways/http", listOf("protocol/runtime", "protocol"), serverTests),
        Rule("gateways/*", listOf("client/sdk", "harness/api", "protocol"), serverTests),
        Rule("libs/diagnostics", emptyList(), harnessTests),
        Rule("libs/sources", emptyList(), harnessTests),
        Rule("libs/tailcat", listOf("client/sdk", "server/plugin-api", "protocol"), serverTests + "server/core"),
        Rule("server/jvm", hostTo, serverTests),
        Rule("server/embedded", hostTo, serverTests),
        Rule("server/remote", listOf("server/plugin-api", "client/sdk"), serverTests),
        Rule("apps/*", listOf("*")),
        Rule("testing/*", listOf("*")),
    )

    /** Edges that break a rule today; each needs its reason, and the test fails once one is no longer needed. */
    val exceptions = emptyMap<String, String>()

    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    fun modules() = Regex("""include\(":([^"]+)"\)""").findAll(File(root, "settings.gradle.kts").readText())
        .map { it.groupValues[1].replace(':', '/') }.toList()

    /** The type-safe project accessor Gradle generates for a module path: `server/plugin-api` is `projects.server.pluginApi`. */
    fun accessor(module: String) = "projects." + module.split('/').joinToString(".") { segment ->
        segment.split('-').mapIndexed { i, part -> if (i == 0) part else part.replaceFirstChar { it.uppercase() } }.joinToString("")
    }

    fun edges(module: String, build: String = File(root, "$module/build.gradle.kts").readText()): List<Edge> {
        val byAccessor = modules().associateBy(::accessor)
        val edges = mutableListOf<Edge>()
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
            val match = Regex("""^\s*"?(\w+)"?\((projects(?:\.\w+)+)\)\s*$""").find(line) ?: continue
            val (configuration, reference) = match.destructured
            val target = byAccessor[reference] ?: error("$module/build.gradle.kts references $reference, which is not a module")
            edges += Edge(module, target, test = (sourceSet ?: configuration).contains("test", ignoreCase = true))
        }
        return edges
    }

    fun matches(pattern: String, module: String) = when {
        pattern == "*" -> true
        pattern.endsWith("/*") -> module.startsWith(pattern.removeSuffix("*"))
        else -> module == pattern
    }

    fun allEdges() = modules().flatMap(::edges).distinct()

    fun allowed(edge: Edge): Boolean {
        val rule = rules.firstOrNull { matches(it.from, edge.from) } ?: return false
        return (rule.to + if (edge.test) rule.testTo else emptyList()).any { matches(it, edge.to) } || "${edge.from} -> ${edge.to}" in exceptions
    }

    fun closure(start: String): Set<String> {
        val seen = mutableSetOf(start)
        val queue = ArrayDeque(listOf(start))
        while (queue.isNotEmpty()) edges(queue.removeFirst()).filter { !it.test }.forEach { if (seen.add(it.to)) queue += it.to }
        return seen - start
    }
}

val ModuleEdgesTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ModuleEdgesTestFixture() } asContextForEach {
        test("dependency scopes distinguish main and tests") {
            with(it) {
                val build = """
                    commonTest {
                        dependencies {
                            implementation(projects.protocol)
                        }
                    }
                    getByName("jvmAndMobileMain").dependencies {
                        api(projects.harness.api)
                    }
                    dependencies {
                        testImplementation(projects.client.sdk)
                        implementation(projects.server.core)
                    }
                """.trimIndent()
                assertEquals(
                    listOf(Edge("fixture", "protocol", true), Edge("fixture", "harness/api", false),
                        Edge("fixture", "client/sdk", true), Edge("fixture", "server/core", false)),
                    edges("fixture", build),
                )
            }
        }

        test("every module has a layer rule") {
            with(it) {
                val missing = modules().filter { module -> rules.none { matches(it.from, module) } }
                assertTrue(missing.isEmpty(), "Modules without a layer rule in ModuleEdgesTest:\n${missing.joinToString("\n")}")
            }
        }

        test("dependencies stay within the target layering") {
            with(it) {
                val modules = modules().toSet()
                val edges = allEdges()
                val unknown = edges.filter { it.to !in modules }
                assertTrue(unknown.isEmpty(), "Dependencies on modules missing from settings.gradle.kts:\n${unknown.joinToString("\n")}")

                val violations = edges.filterNot(::allowed)
                assertTrue(
                    violations.isEmpty(),
                    """
                    Module dependency edges outside the layering of docs/adr/archive/0029-module-layering-and-standalone-harness.md:
                    ${violations.joinToString("\n") { "  $it" }}

                    Remove the dependency, or change the layering: update the rules in ModuleEdgesTest and the ADR together.
                    """.trimIndent(),
                )
            }
        }

        test("exceptions are still needed") {
            with(it) {
                val actual = allEdges().map { it.toString() }.toSet()
                val stale = exceptions.keys.filter { it !in actual }
                assertTrue(stale.isEmpty(), "Layering exceptions no longer needed; remove them:\n${stale.joinToString("\n")}")
            }
        }

        test("built in harness is standalone") {
            with(it) {
                for (module in listOf("harness/api", "harness/builtin")) {
                    val reached = closure(module).filter { it != "protocol" && it != "libs/sources" && !it.startsWith("harness/") }
                    assertEquals(emptyList(), reached, "$module reaches modules outside harness/, protocol and libs/sources")
                }
            }
        }

        test("clients reach no server code") {
            with(it) {
                val reached = modules().filter { it.startsWith("client/") }.flatMap { module -> closure(module).map { "$module -> $it" } }
                    .filter { !it.substringAfter(" -> ").let { to -> to == "protocol" || to == "protocol/runtime" || to == "libs/diagnostics" || to == "libs/sources" || to.startsWith("client/") } }
                assertEquals(emptyList(), reached, "client modules reach Server, harness, plugin or provider modules")
            }
        }

        test("only apps depend on native bindings") {
            with(it) {
                val users = allEdges().filter { it.to.startsWith("native/") && !it.test && !it.from.startsWith("apps/") && !it.from.startsWith("native/") }
                assertEquals(emptyList(), users, "Only apps/* may depend on native bindings")
            }
        }
    }
}
