package kinuvo.server.rpc

import kinuvo.protocol.plugin.PluginOperations

internal fun RouteBuilder.pluginRoutes() = with(PluginOperations) {
    bind(Installations) { server.settings.installations.list() }
    bind(Installation) { server.settings.installations.get(it.instance) }
    bind(Install) { server.settings.installations.install(it) }
    bind(Configure) { server.settings.installations.configure(it) }
    bind(Approve) { server.settings.installations.approve(it) }
    bind(Uninstall) { server.settings.installations.uninstall(it.instance) }
}
