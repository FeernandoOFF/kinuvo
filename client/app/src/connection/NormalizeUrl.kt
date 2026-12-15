package kinuvo.app.connection

import kinuvo.protocol.*
import kinuvo.protocol.device.Links
/** `host[:port]` or a full URL → `http://host:port`; plain http to a public host only with [allowCleartext]. */
fun normalizeUrl(input: String, allowCleartext: Boolean = false): String {
    val text = input.trim().removeSuffix("/")
    require(!Links.isTailcatInvite(text)) { "Use Tailcat pairing with this invite" }
    val bare = "://" !in text
    val bareHost = if (text.startsWith('[')) text.substringBefore(']') + "]" else text.substringBefore(':').substringBefore('/')
    val scheme = if (bare) { if (privateNetworkHost(bareHost)) "http" else "https" } else text.substringBefore("://").lowercase()
    require(scheme in setOf("http", "https")) { "Use a server address or an HTTP(S) URL" }
    val rest = if (bare) text else text.substringAfter("://")
    val authority = rest.substringBefore('/')
    val host = if (authority.startsWith('[')) authority.substringBefore(']') + "]" else authority.substringBefore(':')
    require(host.isNotBlank() && authority.none { it.isWhitespace() || it in "@?#\\" }) { "Invalid server address" }
    val port = if (authority.startsWith('[')) {
        require(']' in authority && authority.substringAfter(']').let { it.isEmpty() || it.startsWith(':') }) { "Invalid IPv6 address" }
        authority.substringAfter(']').removePrefix(":")
    } else {
        require(authority.count { it == ':' } <= 1) { "Put IPv6 addresses in brackets" }
        authority.substringAfter(':', "")
    }
    val secure = scheme == "https"
    val number = if (port.isEmpty()) { if (bare && !secure) 8787 else if (secure) 443 else 80 } else port.toIntOrNull()
    require(number != null && number in 1..65535) { "Invalid server port" }
    val path = rest.substringAfter('/', "")
    require('?' !in path && '#' !in path) { "Paste a pairing link or a server URL" }
    return "$scheme://$host:$number${if (path.isEmpty()) "" else "/$path"}".also { requireSecureTransport(it, allowCleartext) }
}
