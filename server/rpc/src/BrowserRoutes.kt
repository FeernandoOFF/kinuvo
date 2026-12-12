package kinuvo.server.rpc

import kinuvo.protocol.browser.BrowserOperations

internal fun RouteBuilder.browserRoutes() = with(BrowserOperations) {
    bind(Presentation) { server.browser.presentation(it) }
    bind(SavePresentation) { server.browser.savePresentation(it) }
    bind(Tabs) { server.browser.tabs(it) }
    bind(Command) { server.browser.command(it) }
}
