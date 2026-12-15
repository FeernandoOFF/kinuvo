package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.connection.*

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val NormalizeUrlTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("tailcat secrets are not converted to host urls") {
        assertFailsWith<IllegalArgumentException> { normalizeUrl("kinuvo1:" + "a".repeat(140)) }
    }

    test("accepts bare hosts and full urls") {
        assertEquals("http://100.82.82.99:8787", normalizeUrl("100.82.82.99"))
        assertEquals("http://10.0.2.2:9000", normalizeUrl(" 10.0.2.2:9000 "))
        assertEquals("https://box.ts.net:443", normalizeUrl("https://box.ts.net"))
        assertEquals("http://h:1/custom", normalizeUrl("http://h:1/custom"))
        assertEquals("http://home:80", normalizeUrl("http://home/"))
        assertEquals("http://[::1]:8787", normalizeUrl("[::1]:8787"))
        assertEquals("https://[2001:db8::1]:443", normalizeUrl("https://[2001:db8::1]"))
        assertFailsWith<IllegalArgumentException> { normalizeUrl("https://user:password@host") }
        assertFailsWith<IllegalArgumentException> { normalizeUrl("javascript://host") }
        assertFailsWith<IllegalArgumentException> { normalizeUrl("ws://localhost/ws") }
        assertFailsWith<IllegalArgumentException> { normalizeUrl("wss://host/ws") }
        assertFailsWith<IllegalArgumentException> { normalizeUrl("host:99999") }
    }
}
