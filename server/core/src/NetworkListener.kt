package kinuvo.server

import kinuvo.protocol.*
import kinuvo.protocol.connection.*
import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.application.call
import io.ktor.server.request.receiveChannel
import io.ktor.server.request.path
import io.ktor.server.request.header
import io.ktor.server.response.respondText
import io.ktor.server.response.header
import io.ktor.server.routing.post
import io.ktor.server.routing.options
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.utils.io.readBuffer
import kotlinx.io.readByteArray
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.application.serverConfig
import io.ktor.util.AttributeKey
import kinuvo.protocol.runtime.BrowserAuth
import kinuvo.protocol.runtime.CredentialMode
import kinuvo.protocol.runtime.Credential
import io.ktor.http.ContentType
import io.ktor.server.routing.routing
import kotlinx.coroutines.*
import kotlinx.serialization.json.JsonPrimitive

/**
 * Serves the HTTP [gateway] to Devices that pair and authenticate through [auth], behind the listener's origin and proxy rules.
 */
class NetworkListener(private val runtime: ServerRuntime, private val auth: DeviceAuth, val network: NetworkSecurity = NetworkSecurity(), private val remoteOnly: Boolean = false,
    private val gateway: (Route.(admit: suspend ApplicationCall.() -> Boolean) -> Unit)? = null) {
    init { require(!remoteOnly || !network.behindProxy && network.publicUrl == null && !network.secureProxy("127.0.0.1", "https")) }
    private val limits = NetworkLimits()
    private var engine: EmbeddedServer<*, *>? = null
    var boundPort = 0; private set
    var boundHost = "127.0.0.1"; private set

    /** Listens on the first free of [ports] (any port when none is); returns the port. */
    suspend fun start(host: String, ports: List<Int>): Int {
        check(engine == null) { "Already listening" }
        if (network.publicUrl != null) {
            require(network.behindProxy || ipAddress(host).loopback) { "Public hosting must listen on loopback behind a trusted HTTPS proxy" }
            require(ports.size == 1 && ports.single() in 1..65535) { "Public hosting requires a single fixed port" }
        }
        if (!remoteOnly) {
            auth.publicUrl = network.publicUrl
            auth.learnedUrl = { network.learnedOrigin }
        }
        val server = if (network.publicUrl != null) listen(host, ports.single())
            else ports.filter { portFree(host, it) }.firstNotNullOfOrNull { port -> runCatching { listen(host, port) }.getOrNull() } ?: listen(host, 0)
        engine = server
        boundHost = host
        boundPort = server.engine.resolvedConnectors().first().port
        if (!remoteOnly) {
            auth.port = boundPort
            val address = ipAddress(host)
            auth.addresses = {
                when {
                    network.behindProxy -> emptyList()
                    address.any -> lanAddresses()
                    address.loopback -> emptyList()
                    else -> listOf(address.text)
                }
            }
        }
        return boundPort
    }

    fun stop() { engine?.stop(1_000, 2_000); engine = null }

    private fun listen(host: String, port: Int): EmbeddedServer<*, *> {
        val config = serverConfig {
            parentCoroutineContext = BindFailureHandler
            module {
                routing {
                    for (path in listOf("/auth/session", "/auth/rotate")) options(path) {
                        call.respondText("Forbidden", status = HttpStatusCode.Forbidden)
                    }
                    for (rotate in listOf(false, true)) post(if (rotate) "/auth/rotate" else "/auth/session") {
                        call.response.header("Cache-Control", "no-store")
                        val peer = call.request.local.remoteAddress
                        val forwarded = call.request.header("X-Forwarded-Proto")
                        val hosts = (lanAddresses() + listOf("127.0.0.1", "localhost", "::1", host)).toSet()
                        if (remoteOnly || call.request.header(BrowserAuth.ClientHeader) != BrowserAuth.ClientVersion || call.request.header("Authorization") != null ||
                            call.request.header("Origin") == null || !network.acceptsCookie(call.request.header("Origin"), call.request.header("Host").orEmpty(), hosts, peer, forwarded, call.request.header("X-Forwarded-Host"))) {
                            limits.audit(peer, "browser_origin_or_transport")
                            call.respondText("Forbidden", status = HttpStatusCode.Forbidden); return@post
                        }
                        val source = runCatching { network.source(peer, call.request.header("X-Forwarded-For")) }.getOrNull()
                        if (source == null || call.request.cookies[BrowserAuth.Cookie]?.let(auth::cookieMaxAge) == null && !limits.authenticate(source)) { limits.audit(peer, "authentication_rate"); call.respondText("Try again later", status = HttpStatusCode.TooManyRequests); return@post }
                        if (!limits.open(source)) { call.respondText("Try again later", status = HttpStatusCode.TooManyRequests); return@post }
                        try {
                            val bytes = withTimeoutOrNull(10_000) { call.receiveChannel().readBuffer(BROWSER_AUTH_SIZE + 1).readByteArray() }
                            if (bytes == null || bytes.size > BROWSER_AUTH_SIZE) { call.respondText("Invalid request", status = HttpStatusCode.BadRequest); return@post }
                            val params = runCatching { ProtocolJson.decodeFromString(BrowserSessionParams.serializer(), bytes.decodeToString()) }.getOrNull()
                            if (params == null) { call.respondText("Invalid request", status = HttpStatusCode.BadRequest); return@post }
                            if (params.catalogMajor != CatalogVersion.Current) {
                                call.respondText(ProtocolJson.encodeToString(WireError.serializer(), WireError(WireErrorCode.ProtocolMismatch,
                                    "Incompatible catalog major", JsonPrimitive(CatalogVersion.Current))), ContentType.Application.Json, HttpStatusCode.Conflict); return@post
                            }
                            val existing = call.request.cookies[BrowserAuth.Cookie]?.takeIf { auth.cookieMaxAge(it) != null }
                            if (!rotate && existing != null && params.pairingCode == null && params.token == null) {
                                call.respondText("", status = HttpStatusCode.NoContent); return@post
                            }
                            val token = if (rotate) existing?.let { runtime.rotateBrowserToken(it) }
                                else auth.authenticate(params.device, params.token, params.pairingCode)
                            if (token == null) {
                                limits.audit(source, "authentication_failed")
                                call.respondText("Invalid or expired Device credential", status = HttpStatusCode.Unauthorized); return@post
                            }
                            val maxAge = auth.cookieMaxAge(token)
                            if (maxAge == null) { call.respondText("Invalid Device credential", status = HttpStatusCode.Unauthorized); return@post }
                            call.response.cookies.append(Cookie(BrowserAuth.Cookie, token, CookieEncoding.RAW, maxAge = maxAge,
                                path = "/", secure = true, httpOnly = true, extensions = mapOf("SameSite" to "Strict")))
                            call.respondText("", status = HttpStatusCode.NoContent)
                        } finally { limits.close(source) }
                    }
                    gateway?.invoke(this) {
                        val peer = request.local.remoteAddress
                        val origin = request.header("Origin")
                        val proto = request.header("X-Forwarded-Proto")
                        val hosts = (lanAddresses() + listOf("127.0.0.1", "localhost", "::1", host)).toSet()
                        val admitted = !(remoteOnly && origin != null) && network.acceptsBrowser(origin, request.header("Host").orEmpty(), hosts, peer, proto, request.header("X-Forwarded-Host")) &&
                            !(network.publicUrl != null && origin != null && !network.secureProxy(peer, proto))
                        val cookie = request.cookies[BrowserAuth.Cookie]
                        if (cookie != null) {
                            if (remoteOnly || request.path() == "/auth/device" || request.path().startsWith("/agui/") ||
                                request.header("Authorization") != null || request.header(BrowserAuth.ClientHeader) != BrowserAuth.ClientVersion ||
                                origin == null && request.local.method != HttpMethod.Get ||
                                !network.acceptsCookie(origin, request.header("Host").orEmpty(), hosts, peer, proto, request.header("X-Forwarded-Host"))) return@invoke false
                            if (auth.cookieMaxAge(cookie) != null) attributes.put(GatewayCredential, Credential(cookie, CredentialMode.Cookie))
                        }
                        if (!admitted) { limits.audit(peer, "gateway_origin_or_transport"); return@invoke false }
                        val source = runCatching { network.source(peer, request.header("X-Forwarded-For")) }.getOrNull()
                            ?: return@invoke false
                        if (request.path() == "/auth/device") {
                            val token = request.header("Authorization")?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)?.trim()
                            if ((token == null || runtime.operations.capabilities(Credential(token)) == null) && !limits.authenticate(source)) {
                                limits.audit(source, "authentication_limit"); return@invoke false
                            }
                        }
                        if (remoteOnly && peer == "127.0.0.1") auth.tailcatPeer(request.local.remotePort)?.let { attributes.put(GatewayPeer, it) }
                        true
                    }
                    webApp()
                }
            }
        }
        val server = embeddedServer(CIO, config) { connector { this.port = port; this.host = host } }
        return try { server.start(wait = false) } catch (e: Exception) { server.stop(0, 0); throw e }
    }
}

/** `start` reports a failed bind to its caller, so the accept job's copy of it is not also left to the uncaught-exception handler. */
private val BindFailureHandler = CoroutineExceptionHandler { _, e -> if (!isBindFailure(e)) throw e }

private const val BROWSER_AUTH_SIZE = 4096L

private val GatewayCredential = AttributeKey<Credential>("kinuvo.gateway.credential")

/** Resolves credentials only after the listener's browser and proxy admission. */
fun ApplicationCall.gatewayCredential(): Credential? = if (request.cookies[BrowserAuth.Cookie] != null) attributes.getOrNull(GatewayCredential)
    else request.header("Authorization")?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)?.trim()?.takeIf { it.isNotEmpty() }?.let(::Credential)

private val GatewayPeer = AttributeKey<String>("kinuvo.gateway.peer")

/** Tunnel identity set by this listener after origin, transport and proxy admission. */
fun ApplicationCall.gatewayPeer(): String? = attributes.getOrNull(GatewayPeer)
