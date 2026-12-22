package kinuvo.harness.codex

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** The Codex CLI's own home, the owner's login included: `$CODEX_HOME`, else `~/.codex`. */
fun ownerCodexHome(): File = System.getenv("CODEX_HOME")?.takeIf { it.isNotBlank() }?.let(::File) ?: File(System.getProperty("user.home"), ".codex")

/** What the adapter chooses about a Codex launch; the connection's typed form comes with the catalog entry. */
data class CodexSettings(val executable: String = "codex", val model: String? = null, val ownerHome: () -> File = ::ownerCodexHome)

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
