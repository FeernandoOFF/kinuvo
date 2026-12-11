package kinuvo.server.rpc

import kinuvo.protocol.secret.SecretOperations

internal fun RouteBuilder.secretRoutes() = with(SecretOperations) {
    bind(Status) { server.secrets.providers.map { it.status() } }
    bind(Connect) { server.secrets.connect(it.scheme, it.token) }
    bind(Disconnect) { server.secrets.disconnect(it.scheme) }
    bind(Browse) { server.secrets.browse(it.scheme, it.path) }
    bind(Refresh) { server.secrets.refresh() }
}
