package kinuvo.harness.codex

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The helper's argv: this JVM running [CodexHookHelper] on the Server's own classpath, with flags that favour start-up time. That form only works
 * from a development classpath; a packaged Server supplies its own command to the factory (PR 6), and until it does the hook fails closed.
 */
fun defaultHelperCommand(): List<String> = listOf(
    File(System.getProperty("java.home"), "bin/java").path, "-Xshare:auto", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC",
    "-cp", System.getProperty("java.class.path"), CodexHookHelper::class.java.name,
)

/**
 * The directories whose own Codex config the turn loads: the [cwd] and the git root above it. A directory that is, or contains, one of the
 * [shielded] ones (the owner's home and the parent of their Codex home) is never trusted, since its `.codex` folder could be the owner's own config.
 */
internal fun trustedWorkspaces(cwd: String, shielded: List<File>): List<String> {
    val workspace = runCatching { File(cwd).canonicalFile }.getOrNull() ?: return emptyList()
    val root = generateSequence(workspace) { it.parentFile }.firstOrNull { File(it, ".git").exists() }
    val protectedDirs = shielded.mapNotNull { dir -> runCatching { dir.canonicalFile }.getOrNull() }
    return listOfNotNull(workspace, root).distinct().filter { dir -> protectedDirs.none { it == dir || it.startsWith(dir) } }.map { it.path }
}

private fun shellQuote(value: String) = "'" + value.replace("'", "'\\''") + "'"

/**
 * One Session's private Codex home as each turn's process sees it: the generated profile, the endpoint file the hook helper reads, and the
 * owner's linked sign-in. A turn's [start] rewrites the profile without trust; [trust] rewrites it with the hook key and hash Codex reported.
 */
internal class CodexTurnHost(
    private val home: File,
    private val ownerAuth: File,
    private val helper: List<String>,
    private val io: CoroutineDispatcher,
    private val argv: List<String>,
    private val cwd: String,
    private val launcher: CodexLauncher,
) {
    val configFile = File(home, "config.toml")
    private val endpointFile = File(home, "hook-endpoint")
    private val hookCommand = (helper + endpointFile.path).joinToString(" ", transform = ::shellQuote)
    private var profile: CodexProfile? = null

    fun expectation(webSearch: Boolean, mcp: CodexMcpConfig? = null) = CodexExpectation(
        CodexProfile(hookCommand, webSearch, projects = workspaces(), mcp = mcp), configFile.path, setOfNotNull(mcp?.let { KINUVO_MCP }),
        canonical = { path -> runCatching { File(path).canonicalPath }.getOrDefault(path) },
    )

    private fun workspaces() = trustedWorkspaces(cwd, listOfNotNull(System.getProperty("user.home")?.let(::File), ownerAuth.parentFile?.parentFile))

    /** Starts the turn's process; its [capability], when it has Kinuvo MCP, is the only credential it is given, as an environment variable. */
    suspend fun start(scope: CoroutineScope, expectation: CodexExpectation, endpoint: CodexHookEndpoint, capability: String? = null): CodexProcess {
        withContext(io) {
            prepareCodexHome(home, ownerAuth, expectation.profile.toToml())
            endpoint.write(endpointFile)
        }
        profile = expectation.profile
        return CodexProcess.start(argv, scope, io, cwd, mapOf("CODEX_HOME" to home.path) + listOfNotNull(capability?.let { MCP_CAPABILITY_VAR to it }), launcher)
    }

    /** Enrolls exactly the [key] and [hash] Codex reported for the generated hook; nothing else is ever trusted. */
    suspend fun trust(key: String, hash: String): CodexProfile {
        val enrolled = checkNotNull(profile).copy(trusted = key to hash)
        withContext(io) { configFile.writeText(enrolled.toToml()) }
        profile = enrolled
        return enrolled
    }
}
