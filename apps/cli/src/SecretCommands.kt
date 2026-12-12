package kinuvo.cli

import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import kinuvo.protocol.*
import kinuvo.protocol.secret.*
internal class SecretCommands : Group(
    "secrets", "Connect the Server's password managers for references in config: \${pass://…} (Proton Pass), \${op://…} (1Password), \${bws://…} (Bitwarden).",
    SecretsStatus(), ConnectSecrets(), DisconnectSecrets(), BrowseSecrets(), RefreshSecrets(),
)

private class SecretsStatus : ServerCommand("status", "Show each password manager and whether it's connected.") {
    override suspend fun run() {
        val all = session.call { client.call(SecretOperations.Status, Unit) }
        echo(table(listOf("SCHEME", "NAME", "CONNECTED", "TOKEN IN", "STATUS"), all.map {
            listOf("${it.scheme}://", it.name, if (it.connected) "yes" else "no", it.tokenStorage, it.detail)
        }))
    }
}

private class ConnectSecrets : ServerCommand("connect", "Save an access token and sign in: paste the token when asked, or pipe it (pbpaste | kinuvo secrets connect --scheme op).") {
    private val scheme by option("--scheme", help = "pass, op or bws").default("pass")

    override suspend fun run() {
        val token = System.console()?.readPassword("Access token: ")?.let(::String) ?: generateSequence(::readlnOrNull).joinToString("\n")
        val status = session.call { client.call(SecretOperations.Connect, ConnectSecretsParams(scheme, token.trim())) }
        echo("${status.name}: ${status.detail}")
    }
}

private class DisconnectSecrets : ServerCommand("disconnect", "Forget the access token and sign out.") {
    private val scheme by option("--scheme").default("pass")

    override suspend fun run() {
        val status = session.call { client.call(SecretOperations.Disconnect, SecretProviderRef(scheme)) }
        echo("${status.name}: disconnected")
    }
}

private class BrowseSecrets : ServerCommand("browse", "List vaults (or projects), their items, or an item's fields (names only).") {
    private val path by argument("VAULT [ITEM]").multiple()
    private val scheme by option("--scheme").default("pass")

    override suspend fun run() {
        val levels = session.call { client.call(SecretOperations.Status, Unit) }.firstOrNull { it.scheme == scheme }?.levels ?: 3
        val entries = session.call { client.call(SecretOperations.Browse, BrowseSecretsParams(scheme, path)) }
        if (path.size == levels - 1) entries.forEach { echo(secretReference(scheme, path + it.name)) }
        else echo(table(listOf("NAME", "KIND"), entries.map { listOf(it.name, it.kind) }))
    }
}

private class RefreshSecrets : ServerCommand("refresh", "Forget cached secrets so the next use reads them again.") {
    override suspend fun run() {
        session.call { client.call(SecretOperations.Refresh, Unit) }
        echo("Refreshed")
    }
}
