package kinuvo.harness.codex

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.FileVisitResult
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** The Codex CLI's own home, the owner's login included: `$CODEX_HOME`, else `~/.codex`. */
fun ownerCodexHome(): File = System.getenv("CODEX_HOME")?.takeIf { it.isNotBlank() }?.let(::File) ?: File(System.getProperty("user.home"), ".codex")

/** Where the owner's Codex login lives; the executable and model come from the connection. */
data class CodexSettings(val ownerHome: () -> File = ::ownerCodexHome)

/** Credentials only: file storage, so the login the owner's CLI keeps in `auth.json` is the one a private home can share. */
private const val HOME_CONFIG = "cli_auth_credentials_store = \"file\"\n"

private const val AUTH_FILE = "auth.json"

/**
 * A private Codex home holds a Session's config, hooks and thread state, so the owner's `~/.codex` configuration, plugins and skills never load.
 * Its `auth.json` links to the owner's so a token refresh by either stays in sync; nothing else of the owner's home is read or copied.
 */
internal fun prepareCodexHome(home: File, ownerAuth: File, config: String = HOME_CONFIG) {
    if (!home.isDirectory && !home.mkdirs()) throw IOException("Could not create the Codex home")
    File(home, "config.toml").writeText(config)
    val link = File(home, AUTH_FILE).toPath()
    val target = ownerAuth.toPath()
    if (Files.isSymbolicLink(link)) {
        if (Files.readSymbolicLink(link) == target) return
        Files.delete(link)
    } else if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) return
    Files.createSymbolicLink(link, target)
}

internal fun homeName(sessionId: String) = sessionId.replace(Regex("[^A-Za-z0-9._-]"), "_").replace(Regex("^\\.+"), "_").take(100).ifEmpty { "_" }

/** Removes [file] and everything under it, never following a link out of it: a Session home's `auth.json` link goes, the owner's login stays. */
internal fun deleteWithoutFollowingLinks(file: File) {
    val root = file.toPath()
    if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
        override fun visitFile(file: Path, attrs: BasicFileAttributes) = FileVisitResult.CONTINUE.also { Files.delete(file) }
        override fun postVisitDirectory(dir: Path, exc: IOException?) = FileVisitResult.CONTINUE.also { Files.delete(dir) }
    })
}
