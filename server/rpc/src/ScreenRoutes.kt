package kinuvo.server.rpc

import kinuvo.protocol.screen.ScreenOperations

internal fun RouteBuilder.screenRoutes() = with(ScreenOperations) {
    bind(Open) { caller.screens.open(caller.requireDevice(), it) }
    bind(List) { caller.screens.list(it) }
    bind(Watch) { caller.screens.watch(it) }
    bind(Unwatch) { caller.screens.unwatch(it); caller.unwatchScreen(it) }
    bind(Ack) { caller.screens.ack(it) }
    bind(Control) { caller.screens.control(caller.requireDevice(), it) }
    bind(Input) { caller.screens.input(caller.requireDevice(), it) }
    bind(Command) { caller.screens.command(caller.requireDevice(), it) }
}
