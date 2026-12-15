package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import com.lemonappdev.konsist.api.Konsist
import com.lemonappdev.konsist.api.declaration.KoClassDeclaration
import com.lemonappdev.konsist.api.declaration.KoFunctionDeclaration
import com.lemonappdev.konsist.api.declaration.KoInterfaceDeclaration
import com.lemonappdev.konsist.api.declaration.KoPropertyDeclaration
import com.lemonappdev.konsist.api.provider.KoNameProvider
import com.lemonappdev.konsist.api.provider.KoTextProvider
import java.io.File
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
                    var audited = file.text
                    for (declaration in file.declarations(true, true)) {
                        if (declaration !is KoNameProvider || declaration !is KoTextProvider) continue
                        val kind = when (declaration) {
                            is KoFunctionDeclaration -> "fun"
                            is KoClassDeclaration -> "class"
                            is KoInterfaceDeclaration -> "interface"
                            is KoPropertyDeclaration -> "property"
                            else -> continue
                        }
                        val key = "$path#$kind:${declaration.name}"
                        if (key in legacyTransportDeclarations) {
                            seen[key] = (seen[key] ?: 0) + 1
                            audited = audited.replace(declaration.text, "")
                        }
                    }
                    val failures = transportViolations(audited, file.text != audited)
                    assertTrue(failures.isEmpty(), "$path: $failures\n${audited.lines().filter { line -> failures.any { it in line } }.joinToString("\n")}")
                }
                assertTrue(legacyTransportDeclarations.all { seen[it] == 1 }, "Stale or ambiguous transport allowlist: $seen")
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

        test("routes do not reach agent runtime") {
            with(it) {
                val files = sources("server/rpc")
                assertTrue(files.isNotEmpty())
                for (file in files) {
                    assertTrue("AgentRuntime" !in file.text && ".harness" !in file.text, file.path)
                }
            }
        }
    }
}

// Step 8 removes these declarations; the provider's voice sideband remains.
private val legacyTransportDeclarations = setOf(
    "protocol/src/FrameConnection.kt#interface:FrameConnection",
    "server/core/src/ServerRuntime.kt#class:Client",
    "server/core/src/ServerRuntime.kt#fun:serve",
    "server/core/src/ServerRuntime.kt#fun:serveConnection",
    "server/core/src/NetworkListener.kt#fun:legacySocketPlugin",
    "server/core/src/NetworkListener.kt#fun:legacyWebSocket",
    "server/core/src/NetworkListener.kt#fun:connection",
    "server/embedded/src/EmbeddedServerHost.kt#fun:connect",
    "providers/codex/src/CodexLiveCalls.kt#fun:codexLiveHttpClient",
    "providers/codex/src/CodexLiveCalls.kt#fun:ktorSidebands",
    "providers/codex/src/CodexLiveCalls.kt#property:SIDEBAND_URL",
)

private fun transportViolations(source: String, hasExemption: Boolean = false): List<String> {
    val imports = Regex("(?m)^import ([^\\s]+)(?: as (\\w+))?[^\\n]*").findAll(source).toList()
    var body = source
    val names = mutableSetOf("FrameConnection")
    val failures = mutableListOf<String>()
    for (match in imports) {
        val qualified = match.groupValues[1]
        if (qualified.startsWith("io.ktor.") && "websocket" in qualified.lowercase() ||
            qualified.endsWith(".FrameConnection") || qualified.endsWith("ServerRuntime.serve")) {
            names += match.groupValues[2].ifEmpty { qualified.substringAfterLast('.') }
            if (!hasExemption) failures += qualified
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
