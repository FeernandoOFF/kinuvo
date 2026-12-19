package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoClassDeclaration
import com.lemonappdev.konsist.api.declaration.KoFunctionDeclaration
import com.lemonappdev.konsist.api.declaration.KoFileDeclaration
import com.lemonappdev.konsist.api.declaration.KoInterfaceDeclaration
import com.lemonappdev.konsist.api.declaration.KoPropertyDeclaration
import com.lemonappdev.konsist.api.provider.KoNameProvider
import com.lemonappdev.konsist.api.provider.KoTextProvider
import java.io.File
import java.nio.file.Files
import kotlin.test.assertTrue

private class ArchitectureTestFixture {
    val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    // Explicit paths avoid project discovery, which expects .git to be a directory.
    fun sources(directory: String) = File(root, directory).walkTopDown()
        .onEnter { it.name != "build" && !it.name.startsWith(".") }
        .filter { it.isDirectory && (it.name == "src" || it.name.startsWith("src@")) }
        .flatMap { Konsist.scopeFromExternalDirectory(it.absolutePath).files.asSequence() }.toList()
}

val ArchitectureTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ArchitectureTestFixture() } asContextForEach {
        test("clients import no server or harness") {
            with(it) {
                val files = sources("client")
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue(file.imports.none { it.name.startsWith("kinuvo.server.") || it.name.startsWith("kinuvo.harness.") }, file.path)
                }
            }
        }

        test("protocol imports no other kinuvo layer") {
            with(it) {
                val files = sources("protocol")
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue(file.imports.none { it.name.startsWith("kinuvo.") && !it.name.startsWith("kinuvo.protocol.") }, file.path)
                }
            }
        }

        test("production clients use HTTP or the direct port") {
            with(it) {
                val roots = listOf("apps", "client", "gateways", "harness", "libs", "plugins", "protocol", "providers", "server", "testing")
                val seen = mutableMapOf<String, Int>()
                for (file in roots.flatMap(::sources)) {
                    val path = File(file.path).relativeTo(root).invariantSeparatorsPath
                    val failures = transportViolations(file, path, seen)
                    assertTrue(failures.isEmpty(), "$path: $failures")
                }
                assertTrue(sidebandDeclarations.all { seen[it] == 1 }, "Stale or ambiguous transport allowlist: $seen")
            }
        }

        test("transport rule catches qualified and aliased references") {
            for (source in listOf(
                "val c: kinuvo.protocol.FrameConnection? = null",
                "import kinuvo.protocol.FrameConnection as Wire\nval c: Wire? = null",
                "import io.ktor.client.plugins.websocket.webSocketSession as open\nsuspend fun f() = http.open(url)",
                "fun f() = io.ktor.websocket.Frame.Text(text)",
                "fun f(runtime: kinuvo.server.ServerRuntime) = runtime.serve(connection)",
                "import kinuvo.server.ServerRuntime as Runtime\nfun f(server: Runtime) = server.serve(connection)",
                "import kinuvo.server.ServerRuntime as R\ntypealias Host = R\nfun f(server: Host) = server.serve(connection)",
                "val c = KinuvoClient(\"ws://localhost/ws\", \"client\")",
                "val c = KinuvoClient(\"http://localhost/ws\", \"client\")",
            )) assertTrue(transportViolations(source).isNotEmpty(), source)
        }

        test("transport exemptions apply only to named declarations") {
            val directory = Files.createTempDirectory("transport-rule").toFile()
            try {
                val file = File(directory, "CodexLiveCalls.kt")
                val allowed = "suspend fun ktorSidebands() = http.webSocket(url) {}"
                for (source in listOf(
                    "import io.ktor.client.plugins.websocket.*\n$allowed",
                    "import io.ktor.client.plugins.websocket.webSocket\n$allowed\nsuspend fun added() = http.webSocket(url) {}",
                    "$allowed\nsuspend fun added() = io.ktor.client.plugins.websocket.webSocketSession(url)",
                    "import io.ktor.client.plugins.websocket.webSocket as open\nsuspend fun ktorSidebands() = http.open(url) {}\nsuspend fun added() = http.open(url) {}",
                    "import io.ktor.client.plugins.websocket.webSocketSession\n$allowed\nsuspend fun added() = http.webSocketSession(url)",
                )) {
                    file.writeText(source)
                    val parsed = Konsist.scopeFromExternalDirectory(directory.absolutePath).files.single()
                    assertTrue(transportViolations(parsed, "providers/codex/src/CodexLiveCalls.kt").isNotEmpty(), source)
                }
                file.writeText("import io.ktor.client.plugins.websocket.webSocket\n$allowed\nfun ordinary() = Unit")
                val parsed = Konsist.scopeFromExternalDirectory(directory.absolutePath).files.single()
                assertTrue(transportViolations(parsed, "providers/codex/src/CodexLiveCalls.kt").isEmpty())
            } finally { directory.deleteRecursively() }
        }

        test("a by decorator of an ExecutionFactory that overrides the old open also overrides open(binding), and of a ported session prompt with submit") {
            with(it) {
                val roots = listOf("apps", "gateways", "harness", "plugins", "providers", "server", "testing")
                val files = roots.flatMap { File(root, it).walkTopDown().onEnter { dir -> dir.name != "build" && !dir.name.startsWith(".") }.filter { f -> f.isFile && f.extension == "kt" }.toList() }
                    .filterNot { f -> f.name == "PromptBridgeTest.kt" }
                var seen = 0
                for (file in files) {
                    val text = file.readText()
                    for (match in Regex("""ExecutionFactory\s+by\s""").findAll(text)) {
                        val body = decoratorBody(text, match.range.last)
                        seen++
                        if ("state: ExecutionState" in body) assertTrue("binding: SessionBinding" in body, "${file.name}: a factory decorator must override open(binding) too")
                    }
                    for (match in Regex("""ExecutionSession\s+by\s""").findAll(text)) {
                        val body = decoratorBody(text, match.range.last)
                        if ("fun prompt(" in body && "fun submit(" !in body) assertTrue("bridge" in text, "${file.name}: a session decorator of a ported session must override submit with prompt")
                    }
                }
                assertTrue(seen > 0)
            }
        }

        test("routes do not reach agent runtime") {
            with(it) {
                val files = sources("server/rpc")
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue("AgentRuntime" !in file.text && ".harness" !in file.text, file.path)
                }
            }
        }

        test("only the Koog adapter and provider modules import Koog's graph, strategy or feature types") {
            with(it) {
                val forbidden = listOf("ai.koog.agents.core.agent", "ai.koog.agents.core.dsl", "ai.koog.agents.features")
                val adapter = File(root, "harness/builtin/src/KoogModelClient.kt").absolutePath
                val files = listOf("apps", "client", "gateways", "harness", "libs", "plugins", "protocol", "server", "testing")
                    .flatMap(::sources).filterNot { it.path == adapter }
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue(file.imports.none { imp -> forbidden.any { imp.name.startsWith(it) } }, file.path)
                }
            }
        }
    }
}

// Provider voice sidebands are independent of the Device transport.
private val sidebandDeclarations = setOf(
    "providers/codex/src/CodexLiveCalls.kt#fun:codexLiveHttpClient",
    "providers/codex/src/CodexLiveCalls.kt#fun:ktorSidebands",
    "providers/codex/src/CodexLiveCalls.kt#property:SIDEBAND_URL",
)

private fun transportViolations(file: KoFileDeclaration, path: String, seen: MutableMap<String, Int> = mutableMapOf()): List<String> {
    val exemptions = file.declarations(true, true).mapNotNull { declaration ->
        if (declaration !is KoNameProvider || declaration !is KoTextProvider) return@mapNotNull null
        val kind = when (declaration) {
            is KoFunctionDeclaration -> "fun"
            is KoClassDeclaration -> "class"
            is KoInterfaceDeclaration -> "interface"
            is KoPropertyDeclaration -> "property"
            else -> return@mapNotNull null
        }
        val key = "$path#$kind:${declaration.name}"
        if (key !in sidebandDeclarations) return@mapNotNull null
        seen[key] = (seen[key] ?: 0) + 1
        declaration.text
    }
    return transportViolations(file.text, exemptions)
}

private fun transportViolations(source: String, exemptions: List<String> = emptyList()): List<String> {
    val imports = Regex("(?m)^import ([^\\s]+)(?: as (\\w+))?[^\\n]*").findAll(source).toList()
    var body = exemptions.fold(source) { text, declaration -> text.replace(declaration, "") }
    val names = mutableSetOf("FrameConnection")
    val failures = mutableListOf<String>()
    for (match in imports) {
        val qualified = match.groupValues[1]
        if (qualified.startsWith("io.ktor.") && "websocket" in qualified.lowercase() ||
            qualified.endsWith(".FrameConnection") || qualified.endsWith("ServerRuntime.serve")) {
            val name = match.groupValues[2].ifEmpty { qualified.substringAfterLast('.') }
            names += name
            if (name == "*" || exemptions.none { Regex("\\b${Regex.escape(name)}\\b").containsMatchIn(withoutComments(it, strings = true)) }) failures += qualified
        }
        body = body.replace(match.value, "")
    }
    val literals = withoutComments(body)
    body = withoutComments(body, strings = true)
    for (name in names) if (Regex("\\b${Regex.escape(name)}\\b").containsMatchIn(literals)) failures += name
    if (Regex("io\\.ktor\\.[a-zA-Z0-9_.]*websocket", RegexOption.IGNORE_CASE).containsMatchIn(literals)) failures += "qualified WebSocket"
    if (Regex("[\"'](?:ws|wss)://|[\"'][^\"'\\n]*/ws(?:[\"'?/])").containsMatchIn(literals)) failures += "WebSocket URL"
    val runtimeTypes = imports.filter { it.groupValues[1] == "kinuvo.server.ServerRuntime" }
        .mapTo(mutableSetOf("ServerRuntime")) { it.groupValues[2].ifEmpty { "ServerRuntime" } }
    val aliases = Regex("typealias\\s+(\\w+)\\s*=\\s*(?:kinuvo\\.server\\.)?(\\w+)").findAll(body).toList()
    do {
        val added = aliases.filter { it.groupValues[2] in runtimeTypes }.count { runtimeTypes.add(it.groupValues[1]) }
    } while (added > 0)
    val receivers = runtimeTypes.flatMap { type ->
        val typed = Regex("(\\w+)\\s*:\\s*(?:kinuvo\\.server\\.)?${Regex.escape(type)}\\b").findAll(body).map { it.groupValues[1] }
        val constructed = Regex("(?:val|var)\\s+(\\w+)\\s*=\\s*(?:kinuvo\\.server\\.)?${Regex.escape(type)}\\s*\\(").findAll(body).map { it.groupValues[1] }
        typed.toList() + constructed.toList()
    } + runtimeTypes + "runtime"
    for (receiver in receivers) if (Regex("\\b${Regex.escape(receiver)}\\s*(?:\\.|::)\\s*serve\\b").containsMatchIn(body)) failures += "ServerRuntime.serve"
    return failures
}

private fun withoutComments(text: String, strings: Boolean = false): String = buildString(text.length) {
    var at = 0
    while (at < text.length) {
        val start = at
        when {
            text.startsWith("//", at) -> {
                at = text.indexOf('\n', at).takeIf { it >= 0 } ?: text.length
                append(' ')
            }
            text.startsWith("/*", at) -> {
                at += 2
                var depth = 1
                while (at < text.length && depth > 0) {
                    when {
                        text.startsWith("/*", at) -> { depth++; at += 2 }
                        text.startsWith("*/", at) -> { depth--; at += 2 }
                        else -> at++
                    }
                }
                append(' ')
            }
            text.startsWith("\"\"\"", at) -> {
                at = text.indexOf("\"\"\"", at + 3).takeIf { it >= 0 }?.plus(3) ?: text.length
                if (strings) append(' ') else append(text, start, at)
            }
            text[at] == '\"' || text[at] == '\'' -> {
                val quote = text[at++]
                while (at < text.length) {
                    val char = text[at++]
                    if (char == '\\' && at < text.length) at++ else if (char == quote) break
                }
                if (strings) append(' ') else append(text, start, at)
            }
            else -> append(text[at++])
        }
    }
}


/** The braces after [from], or empty when the decorator has no body. */
private fun decoratorBody(text: String, from: Int): String {
    val open = text.indexOf('{', from).takeIf { it >= 0 } ?: return ""
    var depth = 0
    for (at in open until text.length) {
        when (text[at]) {
            '{' -> depth++
            '}' -> if (--depth == 0) return text.substring(open, at + 1)
        }
    }
    return text.substring(open)
}
