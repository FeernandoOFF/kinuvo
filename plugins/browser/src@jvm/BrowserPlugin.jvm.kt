package kinuvo.plugins.browser

import kotlinx.coroutines.CoroutineDispatcher
import java.io.File
import kinuvo.server.plugin.BrowserService

fun BrowserPlugin(home: File, io: CoroutineDispatcher, browser: BrowserService = BrowserRuntime(home, io)): BrowserPlugin = BrowserPlugin(browser)
