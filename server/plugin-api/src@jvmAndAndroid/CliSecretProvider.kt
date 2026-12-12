package kinuvo.server.plugin

import kotlinx.coroutines.CancellationException
import kinuvo.protocol.secret.SecretEntry
import kinuvo.protocol.secret.SecretProviderStatus
import kinuvo.protocol.secret.SecretRefusal
import java.io.File
import java.io.IOException

/**
 * A password manager reached through its [cli] on the Server, signed in with a token kept in the OS [keychain], else read
 * from [tokenVariable] in the Server home's `.env` (through [env], Kinuvo's `.env` files, which aren't passed on to other
 * processes). Tokens go to the CLI through its environment, never its arguments.
 */
abstract class CliSecretProvider(
    home: File,
    protected val cli: String,
    private val keychain: Keychain?,
    private val env: () -> Map<String, String>,
) : SecretProvider {
    /** The `.env` variable holding the token where there's no keychain, e.g. `OP_SERVICE_ACCOUNT_TOKEN`. */
    protected abstract val tokenVariable: String
    /** How to install [cli] on the Server. */
    protected abstract val install: String
    /** Where to create a token, shown until one is added. */
    protected abstract val tokenHelp: String
    /** Lowercase fragments of what the CLI prints when it refuses a token itself, as opposed to failing to reach its service. */
    protected abstract val rejections: List<String>
    /** How many names a reference has, e.g. vault, item and field. */
    protected open val levels = 3

    /** Checks [token] signs in, before it's kept. */
    protected abstract suspend fun verify(token: String)
    /** What browsing the top level found, e.g. "3 vaults shared with Kinuvo". */
    protected abstract fun found(entries: List<SecretEntry>): String
    /** The token in what the user pasted. */
    protected open fun parse(pasted: String): String = pasted.trim().also {
        if (it.isEmpty() || it.any(Char::isWhitespace)) invalidToken()
    }
    protected fun invalidToken(): Nothing = throw SecretProviderRefused(SecretRefusal.InvalidToken)
    protected open suspend fun signOut() {}

    private val envFile = File(home, ".env")
    private val tool = cli.substringAfterLast('/')

    override suspend fun status(): SecretProviderStatus {
        val status = SecretProviderStatus(scheme, name, tokenStorage = keychain?.name ?: "$tokenVariable in $envFile", levels = levels)
        val present = try {
            installed()
        } catch (e: SecretProviderRefused) {
            return status.copy(installed = true, detail = e.refusal.text)
        }
        if (!present) return status.copy(detail = "Install $tool on the Server: $install")
        if (stored() == null) return status.copy(installed = true, detail = tokenHelp)
        return runCatching { browse(emptyList()) }.onFailure { if (it is CancellationException) throw it }.fold(
            { status.copy(installed = true, connected = true, detail = "Signed in; ${found(it)}") },
            { status.copy(installed = true, connected = true, detail = ((it as? SecretProviderRefused)?.refusal ?: SecretRefusal.CheckFailed).text) },
        )
    }

    override suspend fun connect(token: String) {
        val parsed = parse(token)
        if (parsed.any { it.isISOControl() }) invalidToken()
        val keychain = keychain ?: refuse(SecretRefusal.NoKeychain)
        if (!installed()) refuse(SecretRefusal.CliMissing)
        try {
            verify(parsed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecretProviderRefused) {
            throw e
        } catch (e: Exception) {
            val stderr = (e as? ProcessFailed)?.message.orEmpty().lowercase()
            refuse(if (rejections.any { it in stderr }) SecretRefusal.TokenRejected else SecretRefusal.CheckFailed)
        }
        keychain.write(parsed)
    }

    override suspend fun disconnect() {
        keychain?.delete()
        if (!env()[tokenVariable].isNullOrBlank()) refuse(SecretRefusal.HeldInEnv)
        signOut()
    }

    protected suspend fun stored() = keychain?.read() ?: env()[tokenVariable]?.takeIf { it.isNotBlank() }

    protected suspend fun token() = stored() ?: refuse(SecretRefusal.NotConnected)

    /** [cli] with [args] and [env] added to its environment; fails when it isn't installed. */
    protected suspend fun exec(args: List<String>, env: Map<String, String> = emptyMap()): ProcessOutput = try {
        if (env[tokenVariable]?.any { it.isISOControl() } == true) invalidToken()
        runProcess(listOf(cli) + args, env)
    } catch (_: IOException) {
        refuse(SecretRefusal.CliMissing)
    }

    private fun refuse(refusal: SecretRefusal): Nothing = throw SecretProviderRefused(refusal)

    /** Runs `[cli] --version`. */
    protected open suspend fun probe(): ProcessOutput = runProcess(listOf(cli, "--version"))

    /** Whether [cli] exists; one that is there but fails or times out is a refused check, not a missing CLI. */
    private suspend fun installed(): Boolean = try {
        probe().ok || refuse(SecretRefusal.CheckFailed)
    } catch (_: IOException) {
        false
    } catch (e: CancellationException) {
        throw e
    } catch (e: SecretProviderRefused) {
        throw e
    } catch (_: Exception) {
        refuse(SecretRefusal.CheckFailed)
    }

    companion object {
        /** The first of [paths] that can run, else [name] from the `PATH`. */
        fun executable(name: String, vararg paths: String) = paths.firstOrNull { File(it).canExecute() } ?: name
    }
}
