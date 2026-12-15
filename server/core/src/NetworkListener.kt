package kinuvo.server

import kinuvo.protocol.*
import kinuvo.protocol.connection.*
import io.ktor.server.application.Application
import io.ktor.server.application.install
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
import io.ktor.server.engine.embeddedServer
import io.ktor.util.AttributeKey
import kinuvo.protocol.runtime.BrowserAuth
import kinuvo.protocol.runtime.CredentialMode
import kinuvo.protocol.runtime.Credential
import io.ktor.http.ContentType
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.Frame as WsFrame
import io.ktor.websocket.readText
import io.ktor.websocket.close as closeWebSocket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Serves [runtime] over WebSockets to Devices on the network, which pair and authenticate through [auth]. [gateway] mounts more
 * routes, the HTTP gateway's, behind the same origin and proxy rules as the WebSocket; it gets those rules as its `admit` check.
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

    private fun Application.legacySocketPlugin() {
        install(WebSockets) { pingPeriodMillis = 15_000; maxFrameSize = preauthTransportFrameSize(PREAUTH_FRAME_SIZE, SESSION_FRAME_SIZE) }
    }

    private fun Route.legacyWebSocket(host: String) {
        webSocket("/ws") {
            val peer = call.request.local.remoteAddress
            val hosts = (lanAddresses() + listOf("127.0.0.1", "localhost", "::1", host)).toSet()
            if (remoteOnly && call.request.header("Origin") != null || !network.acceptsBrowser(call.request.header("Origin"), call.request.header("Host").orEmpty(), hosts, peer, call.request.header("X-Forwarded-Proto"), call.request.header("X-Forwarded-Host")) ||
                network.publicUrl != null && call.request.header("Origin") != null && !network.secureProxy(peer, call.request.header("X-Forwarded-Proto"))) { limits.audit(peer, "websocket_origin_or_transport"); closeWebSocket(); return@webSocket }
            val source = runCatching { network.source(peer, call.request.header("X-Forwarded-For")) }.getOrNull()
            if (source == null || !limits.open(source)) { limits.audit(peer, "connection_limit"); closeWebSocket(); return@webSocket }
            try {
                val browser = call.request.header("Origin") != null
                val credential = if (browser) call.request.cookies[BrowserAuth.Cookie]?.takeIf { auth.cookieMaxAge(it) != null } else null
                if (browser && credential == null) { closeWebSocket(); return@webSocket }
                val tailcatPeer = if (remoteOnly && peer == "127.0.0.1") auth.tailcatPeer(call.request.local.remotePort) else null
                val connection = connection(credential) { frame ->
                    val params = (frame as? Frame.Request)?.takeIf { it.method == ConnectionOperations.Connect.name }?.let {
                        runCatching { ProtocolJson.decodeFromJsonElement(ConnectParams.serializer(), it.params) }.getOrNull()
                    }
                    credential?.let(auth::valid) == true || params?.token?.let(auth::valid) == true || limits.authenticate(source)
                }
                runtime.serve(connection, tailcatPeer)
            } finally { limits.close(source) }
        }
    }

    private fun listen(host: String, port: Int): EmbeddedServer<*, *> {
        val server = embeddedServer(CIO, port = port, host = host) {
            legacySocketPlugin()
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
                        val bytes = withTimeoutOrNull(10_000) { call.receiveChannel().readBuffer(PREAUTH_FRAME_SIZE + 1).readByteArray() }
                        if (bytes == null || bytes.size > PREAUTH_FRAME_SIZE) { call.respondText("Invalid request", status = HttpStatusCode.BadRequest); return@post }
                        val raw = runCatching { ProtocolJson.parseToJsonElement(bytes.decodeToString()) }.getOrNull() as? JsonObject
                        fun version(key: String) = (raw?.get(key) as? JsonPrimitive)?.intOrNull
                        val version = version("protocolVersion")
                        if (raw == null || version == null || ProtocolVersion.negotiate(version, version("minProtocolVersion") ?: version) == null) {
                            call.respondText(ProtocolJson.encodeToString(ProtocolRange.serializer(), ProtocolRange(ProtocolVersion.Minimum, ProtocolVersion.Current)),
                                ContentType.Application.Json, HttpStatusCode.Conflict); return@post
                        }
                        val params = runCatching { ProtocolJson.decodeFromJsonElement(ConnectParams.serializer(), raw) }.getOrNull()
                        if (params == null) { call.respondText("Invalid request", status = HttpStatusCode.BadRequest); return@post }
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
                legacyWebSocket(host)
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
        return try { server.start(wait = false) } catch (e: Exception) { server.stop(0, 0); throw e }
    }
}

private fun WebSocketSession.connection(credential: String?, authenticate: (Frame) -> Boolean): FrameConnection = object : FrameConnection {
    override val credential = credential
    private var authenticated = false
    override val incoming = flow {
        for (frame in this@connection.incoming) {
            if (frame !is WsFrame.Text) { this@connection.closeWebSocket(); break }
            val text = frame.readText()
            if (!authenticated && text.length > PREAUTH_FRAME_SIZE) { this@connection.closeWebSocket(); break }
            val decoded = runCatching { ProtocolJson.decodeFromString(Frame.serializer(), text) }.getOrNull()
            if (decoded == null || !authenticated && !authenticate(decoded)) { this@connection.closeWebSocket(); break }
            emit(decoded)
        }
    }
    override suspend fun send(frame: Frame) {
        val outgoing = if (frame is Frame.Response && !authenticated && frame.ok) {
            authenticated = true
            this@connection.maxFrameSize = SESSION_FRAME_SIZE
            if (credential != null) frame.copy(payload = ProtocolJson.encodeToJsonElement(ConnectResult.serializer(),
                ProtocolJson.decodeFromJsonElement(ConnectResult.serializer(), frame.payload).copy(token = "browser-session"))) else frame
        } else frame
        this@connection.send(WsFrame.Text(ProtocolJson.encodeToString(Frame.serializer(), outgoing)))
    }
    override suspend fun close() { this@connection.closeWebSocket() }
}

private const val PREAUTH_FRAME_SIZE = 4096L
private const val SESSION_FRAME_SIZE = 15 * 1024 * 1024L

private val GatewayCredential = AttributeKey<Credential>("kinuvo.gateway.credential")

/** Resolves credentials only after the listener's browser and proxy admission. */
fun ApplicationCall.gatewayCredential(): Credential? = if (request.cookies[BrowserAuth.Cookie] != null) attributes.getOrNull(GatewayCredential)
    else request.header("Authorization")?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)?.trim()?.takeIf { it.isNotEmpty() }?.let(::Credential)

private val GatewayPeer = AttributeKey<String>("kinuvo.gateway.peer")

/** Tunnel identity set by this listener after origin, transport and proxy admission. */
fun ApplicationCall.gatewayPeer(): String? = attributes.getOrNull(GatewayPeer)
