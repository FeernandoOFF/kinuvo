package kinuvo.cli

import kinuvo.sources.system
import kinuvo.sources.Sources
import arrow.core.Either
import io.github.oshai.kotlinlogging.KotlinLogging
import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.command.main
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.types.int
import kinuvo.client.DirectTransport
import kinuvo.client.KinuvoClient
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import kinuvo.server.store.AgentFiles
import kinuvo.server.jvm.jvmProviders
import kinuvo.server.jvm.kinuvoHome
import kinuvo.server.jvm.JvmAgentRuntime
import kinuvo.server.jvm.ServeException
import kinuvo.server.jvm.JvmServerHost
import kinuvo.server.jvm.ServeOptions
import kinuvo.tailcat.Tailcat
import java.io.File
import kinuvo.diagnostics.Diagnostics
import kinuvo.diagnostics.jvmAppInfo
import kinuvo.protocol.device.currentPlatform
import kotlinx.io.files.Path
import kinuvo.server.jvm.serve
import kinuvo.server.jvm.LocalServer
import kinuvo.protocol.device.Links
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import java.util.TimeZone

private val log by lazy { KotlinLogging.logger("kinuvo.cli") }

private const val ADDRESS_ORDER = "java.net.preferIPv6Addresses"

/** `kinuvo [serve] [--host 0.0.0.0] [--port 8787]`, `kinuvo login`, or a management command (see `--help`). */
fun main(args: Array<String>): Unit = runBlocking {
    System.setProperty("kotlin-logging.logStartupMessage", "false")
    // Java tries IPv4 first and only one address, so a network with working IPv6 alone reaches nothing.
    if (System.getProperty(ADDRESS_ORDER) == null) System.setProperty(ADDRESS_ORDER, "system")
    Kinuvo(LocalAccess, listOf(Serve(), Login(), ServiceCommands(), TailcatReset()), default = { serve("127.0.0.1", JvmServerHost.DEFAULT_PORT) }).main(args)
}

private class Serve : CoreSuspendingCliktCommand("serve") {
    private val host by option("--host", help = "Interface to listen on").default("127.0.0.1")
    private val port by option("--port").int().default(JvmServerHost.DEFAULT_PORT)
    private val publicUrl by option("--public-url", help = "HTTPS origin advertised by the trusted reverse proxy")
    private val trustedProxy by option("--trusted-proxy", help = "Comma-separated trusted proxy IPs or CIDR ranges; defaults to loopback (plus private ranges with --behind-proxy)")
    private val behindProxy by option("--behind-proxy", help = "Sit behind a reverse proxy in another container: allow a non-loopback bind with an HTTPS origin (or KINUVO_BEHIND_PROXY=1)").flag()
    private val computer by option("--computer", help = "Expose this desktop as a Computer through cua-driver").flag()
    private val tailscale by option("--tailscale", help = "Provide private HTTPS through Tailscale Serve (requires Tailscale with HTTPS enabled)").flag()
    private val tailcat by option("--tailcat", help = "Allow paired Devices to connect from any network through a private Tailcat tunnel").flag()
    private val tailscalePort by option("--tailscale-port", help = "Tailscale HTTPS port").int().default(443)

    override fun help(context: Context) = "Run the Server (the default command)."

    override suspend fun run() = serve(host, port, publicUrl, trustedProxy, computer, tailscale, tailscalePort, behindProxy, tailcat)
}

private class Login : CoreSuspendingCliktCommand("login") {
    private val provider by argument("PROVIDER", help = "Model provider ID; defaults to the only one that signs in").optional()

    override fun help(context: Context) = "Sign in to a model provider with a device code."

    override suspend fun run() {
        val providers = jvmProviders(AgentFiles(kinuvoHome()), Sources.system()).plugins.flatMap { it.providerAdmins }.filter { it.auth != null }
        val target = provider?.let { id -> providers.firstOrNull { it.id == id } ?: throw UsageError("No provider '$id' to sign in to; available: ${providers.joinToString { it.id }}") }
            ?: providers.singleOrNull() ?: throw UsageError("Name a provider: ${providers.joinToString { it.id }}")
        target.auth!!.login { echo("Open ${it.url} and enter code ${it.code} (expires in 15 minutes)") }
        echo("Signed in to ${target.name}.")
    }
}

private suspend fun serve(host: String, port: Int, publicUrl: String? = null, trustedProxy: String? = null, computer: Boolean = false, tailscale: Boolean = false, tailscalePort: Int = 443, behindProxy: Boolean = false, tailcat: Boolean = false) {
    Diagnostics(kinuvoHome(), jvmAppInfo(currentPlatform.displayName)).install("cli")
    serveErrors {
        serve(ServeOptions(host, port, publicUrl, trustedProxy, tailscale, tailscalePort, behindProxy, tailcat), Tailcat, Tailcat) { server, _, _ ->
            if (!computer) return@serve null
            CliComputer(server).also {
                it.connect()
                log.info { "Computer use enabled: Server desktop (cua-driver)." }
            }
        }
    }
}

/** Covers loading the client's classes from the fat jar on a busy machine; a stopped Server refuses at once anyway. */
private const val CONNECT_TIMEOUT_MS = 15_000L

/** The Server running on this machine, or else one started just for the command, without firing Routines. */
private object LocalAccess : ServerAccess {
    override suspend fun <T> useRunning(block: suspend (KinuvoClient) -> T): T {
        val local = LocalServer.read(kinuvoHome())?.takeIf { it.alive } ?: error("No Server running; start `kinuvo serve` or the desktop app first")
        val client = connect(local.host, local.port, local.token) ?: error("The running Server isn't reachable at ${local.host}:${local.port}")
        return client.use(block)
    }

    override suspend fun <T> use(block: suspend (KinuvoClient) -> T): T {
        val home = kinuvoHome()
        LocalServer.read(home)?.takeIf { it.alive }?.let { local ->
            val client = connect(local.host, local.port, local.token) ?: error("A Kinuvo server is running (pid ${local.pid}) but isn't reachable at ${local.host}:${local.port}; if it isn't Kinuvo, delete ${LocalServer.file(home)}")
            return client.use(block)
        }
        return withLocalServer(JvmServerHost(JvmAgentRuntime(home)).apply { auth.pairable = false }, block)
    }

    private suspend fun connect(host: String, port: Int, token: String): KinuvoClient? {
        val client = KinuvoClient("http://${if (':' in host) "[$host]" else host}:$port", "cli", token, timeZone = TimeZone.getDefault().id)
        return withTimeoutOrNull(CONNECT_TIMEOUT_MS) { Either.catch { client.connect() }.getOrNull() }?.let { client } ?: null.also { client.close() }
    }

    private suspend fun <T> KinuvoClient.use(block: suspend (KinuvoClient) -> T): T = try { block(this) } finally { close() }
}

internal suspend fun <T> withLocalServer(server: JvmServerHost, block: suspend (KinuvoClient) -> T): T {
    try {
        server.startRuntime(schedule = false)
        val client = KinuvoClient("local://kinuvo", "cli", timeZone = TimeZone.getDefault().id,
            transport = DirectTransport(server.runtime.operations, server.auth.sessionToken(), backgroundScoped = true, clock = server.harness.sources.clock))
        try { client.connect(); return block(client) } finally { client.dispose() }
    } finally { server.stop() }
}

private class TailcatReset : CoreSuspendingCliktCommand("tailcat-reset") {
    override fun help(context: Context) = "Discard this home's Tailcat identity and every phone paired through it. Stop the Server first; Devices pair again with a new link."
    override suspend fun run() {
        serveErrors {
            try { Tailcat.reset(Path(kinuvoHome().toString(), "tailcat")) }
            catch (e: IllegalStateException) { throw ServeException(e.message ?: "Could not reset Tailcat") }
        }
        echo("Tailcat identity reset. Start the Server with --tailcat and run kinuvo pair to pair Devices again.")
    }
}
