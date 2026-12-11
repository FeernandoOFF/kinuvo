package kinuvo.server.rpc

import kinuvo.protocol.secret.SecretOperations

internal fun RouteBuilder.secretRoutes() = with(SecretOperations) {
    bind(Status) { server.secrets.providers.map { it.status() } }
    bind(Connect) { p -> server.secrets.provider(p.scheme).run { connect(p.token); server.secrets.refresh(); status() } }
    bind(Disconnect) { p -> server.secrets.provider(p.scheme).run { disconnect(); server.secrets.refresh(); status() } }
    bind(Browse) { server.secrets.provider(it.scheme).browse(it.path) }
    bind(Refresh) { server.secrets.refresh() }
}
