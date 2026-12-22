package kinuvo.harness.codex

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipFile

private val HELPER_FLAGS = listOf("-Xshare:auto", "-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-XX:-UsePerfData")
private val INJECTION_VARIABLES = listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH")
private val NESTED_JAR = Regex("^jar:nested:(.+)/!(.+\\.jar)!/?$")

private fun location(type: Class<*>) = runCatching { type.protectionDomain?.codeSource?.location?.toString() }.getOrNull()

/**
 * The helper's argv: [java] running [CodexHookHelper] on an explicit, absolute class path and nothing else, with flags that favour start-up time
 * and the variables that make a JVM load other code cleared. The hook runs in the Agent's working folder, so no path or lookup may depend on it.
 * From a flat class path (a development run, the desktop app) that is the Server's own class path. From the CLI Server's executable jar, whose
 * dependencies are nested jars a class path cannot load, the helper's jars (its own and the Kotlin standard library, found at [locations]) are
 * extracted once into a directory named by their content under [root].
 */
fun defaultHelperCommand(
    root: File,
    java: File = File(System.getProperty("java.home"), "bin/java"),
    classPath: String = System.getProperty("java.class.path"),
    locations: List<String?> = listOf(CodexHookHelper::class.java, Unit::class.java).map(::location),
): List<String> {
    val nested = locations.map { it?.let(NESTED_JAR::matchEntire)?.destructured?.let { (outer, entry) -> outer to entry } }
    val outer = nested.firstOrNull()?.first
    val entries =
        if (outer == null || nested.any { it?.first != outer } || File(classPath).canonicalPath != File(outer).canonicalPath) {
            classPath.split(File.pathSeparator).filter { it.isNotBlank() }.map { File(it).absolutePath }
        } else {
            extractHelperJars(File(outer), nested.map { it!!.second }, root)
        }
    val clean = INJECTION_VARIABLES.flatMap { listOf("-u", it) }
    return listOf("/usr/bin/env") + clean + java.absolutePath + HELPER_FLAGS + listOf("-cp", entries.joinToString(File.pathSeparator), CodexHookHelper::class.java.name)
}

/** Copies the nested [entries] of [outer] into `root/<hash of their contents>` unless they are already there unchanged, drops older directories, and returns their absolute paths. */
internal fun extractHelperJars(outer: File, entries: List<String>, root: File): List<String> = ZipFile(outer).use { zip ->
    val jars = entries.map { entry -> File(entry).name to zip.getInputStream(zip.getEntry(entry) ?: throw IOException("No $entry in ${outer.name}")).use { it.readBytes() } }
    val digest = MessageDigest.getInstance("SHA-256").apply { jars.forEach { (name, bytes) -> update(name.toByteArray()); update(bytes) } }
    val directory = File(root.absoluteFile, digest.digest().joinToString("") { "%02x".format(it) }.take(16))
    Files.createDirectories(directory.toPath())
    val paths = jars.map { (name, bytes) ->
        val target = File(directory, name)
        if (!target.isFile || !target.readBytes().contentEquals(bytes)) {
            val staged = Files.createTempFile(directory.toPath(), name, ".tmp")
            Files.write(staged, bytes)
            Files.move(staged, target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        target.path
    }
    root.listFiles()?.filter { it != directory }?.forEach { runCatching { deleteWithoutFollowingLinks(it) } }
    paths
}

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
