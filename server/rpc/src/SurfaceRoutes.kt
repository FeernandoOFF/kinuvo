package kinuvo.server.rpc

import kinuvo.protocol.surface.SurfaceOperations

internal fun RouteBuilder.surfaceRoutes() = with(SurfaceOperations) {
    bind(Catalogs, ordered = true) { caller.setSurfaceCatalogs(it.catalogs) }
    bind(Image) { server.surfaceImage(it.url) }
}
