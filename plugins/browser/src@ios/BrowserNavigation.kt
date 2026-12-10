package kinuvo.plugins.browser

import kinuvo.protocol.browser.browserAddress

fun browserNavigationAllowed(value: String): Boolean {
    if (value == "about:blank") return true
    val scheme = value.substringBefore("://", "").lowercase()
    if (scheme != "http" && scheme != "https") return false
    val authority = value.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
    if ('@' in authority) return false
    val host = if (authority.startsWith("[")) authority.substringBefore(']') + "]" else authority.substringBefore(':')
    return host.isNotBlank()
}

fun browserDestination(value: String): String = browserAddress(value).also {
    require(browserNavigationAllowed(it)) { "Browser navigation requires HTTP(S) or about:blank, without embedded credentials" }
}
