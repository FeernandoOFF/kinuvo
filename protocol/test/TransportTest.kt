package kinuvo.protocol

import de.infix.testBalloon.framework.core.testSuite

import kotlin.test.*

val TransportTest by testSuite {
    test("public connections require encryption without confusing private prefixes with hostnames") {
        listOf("127.0.0.1", "192.168.1.2", "172.16.0.1", "100.64.0.1", "[::1]", "[fd12::1]", "home.local", "home", "desktop-1").forEach {
            requireSecureTransport("http://$it:8787")
        }
        listOf("example.com", "127.0.0.1.evil.test", "172.32.0.1", "100.128.0.1", "8.8.8.8").forEach {
            assertFailsWith<IllegalArgumentException> { requireSecureTransport("http://$it") }
            requireSecureTransport("https://$it")
        }
        assertFailsWith<IllegalArgumentException> { requireSecureTransport("https://user:password@example.com") }
    }

    test("explicit cleartext allows public links without disabling address validation") {
        requireSecureTransport("http://studio.example.com:8787", allowCleartext = true)
        listOf("wss://studio.example.com", "ws://localhost", "http://", "http://user:password@example.com").forEach {
            assertFailsWith<IllegalArgumentException> { requireSecureTransport(it, allowCleartext = true) }
        }
    }

    test("noncanonical numeric addresses cannot bypass encryption") {
        listOf("134744072", "0x08080808", "010.0.0.1", "0177.0.0.1", "8.8.8", "%38%2e%38%2e%38%2e%38", "０x０8080808").forEach {
            assertFalse(privateNetworkHost(it))
            assertFailsWith<IllegalArgumentException> { requireSecureTransport("http://$it:8787") }
        }
    }
}
