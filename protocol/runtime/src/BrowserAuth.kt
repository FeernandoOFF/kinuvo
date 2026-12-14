package kinuvo.protocol.runtime

/** Same-origin browser requests prove they are Kinuvo clients before using the HttpOnly session cookie. */
object BrowserAuth {
    const val ClientHeader = "Kinuvo-Client"
    const val ClientVersion = "1"
    const val Cookie = "__Host-kinuvo-session"
}
