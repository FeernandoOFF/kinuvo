package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.agent.*
import kinuvo.app.connection.*

import kotlin.test.assertTrue
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertFailsWith
import kinuvo.client.TailcatForward
import kinuvo.client.TailcatForwarder
import kinuvo.client.TailcatPairing
import kinuvo.protocol.device.Links
import kinuvo.protocol.device.PairingCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId

internal class MemoryCredentials : DeviceCredentials {
    private val values = mutableMapOf<String, String>()
    override fun read(server: String) = values[server]
    override fun write(server: String, token: String) { values[server] = token }
    override fun delete(server: String) { values.remove(server) }
}

internal class MemoryPreferences : Preferences {
    val credentials = MemoryCredentials()
    private val values = mutableMapOf<String, String>()
    override fun get(key: String) = values[key]
    override fun set(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
    override fun clear() = values.clear()
}

private object FakeEmbedded : EmbeddedServer {
    override suspend fun endpoint() = Endpoint("http://127.0.0.1:1", "local")
}

private class ServersTestFixture {
    var link = "private-link-one"
    var code = "111111"
    inner class ForwarderFixture : TailcatForwarder  {
        override val supported = true
        override suspend fun pair(invite: String, device: String) = TailcatPairing(link, """{"code":"$code"}""", "Kitchen Mac")
        override suspend fun open(link: String): TailcatForward = error("Not used")
    }
    val forwarder = ForwarderFixture()
    val invite = "kinuvo1:" + "a".repeat(140)
}

val ServersTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServersTestFixture() } asContextForEach {
        test("saved WebSocket addresses are dropped and require pairing again") {
            val prefs = MemoryPreferences()
            prefs["servers"] = """[{"url":"ws://old/ws","serverId":"old"},{"url":"https://current","serverId":"current"}]"""
            prefs["current"] = "ws://old/ws"
            prefs.credentials.write("ws://old/ws", "old-token")
            prefs.credentials.write("https://current", "current-token")
            val servers = Servers(prefs, credentials = prefs.credentials)
            servers.lastView = LastView(AgentId("a"), SessionId("s"))
            assertEquals(listOf("https://current"), servers.all.filterIsInstance<Server.Remote>().map { it.url })
            assertNull(servers.current)
            assertNull(servers.lastView)
            assertNull(prefs.credentials.read("ws://old/ws"))
            assertEquals("current-token", prefs.credentials.read("https://current"))
            assertTrue(servers.pairingRequired)
            assertTrue(Servers(prefs, credentials = prefs.credentials).pairingRequired)
            servers.remember(Server.Remote("https://paired"), "fresh")
            assertTrue(servers.pairingRequired)
            servers.acknowledgePairingRequired()
            assertFalse(servers.pairingRequired)
            assertFalse(Servers(prefs, credentials = prefs.credentials).pairingRequired)
        }

        test("embedded clients always use the direct transport") {
            val prefs = MemoryPreferences()
            val endpoint = Endpoint("local://test", "local", transport = { error("Not opened") })
            val embedded = object : EmbeddedServer { override suspend fun endpoint() = endpoint }
            assertEquals(endpoint.transport, Servers(prefs, embedded, prefs.credentials).endpoint(Server.Embedded).transport)
        }

        test("reset clears embedded secrets and saved connections", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val prefs = MemoryPreferences()
                    var cleared = false
                    val embedded = object : EmbeddedServer {
                        override suspend fun endpoint() = Endpoint("local://test", "local")
                        override suspend fun erase() { cleared = true }
                    }
                    val servers = Servers(prefs, embedded, prefs.credentials)
                    servers.remember(Server.Remote("http://remote"), "secret")
                    servers.onboardingComplete = true
                    servers.reset()
                    assertTrue(cleared)
                    assertNull(prefs.credentials.read("http://remote"))
                    assertFalse(servers.onboardingComplete)
                    assertEquals(listOf(Server.Embedded), servers.all)
                }
            }
        }

        test("reset does not claim success when embedded secrets cannot be cleared", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val prefs = MemoryPreferences()
                    val embedded = object : EmbeddedServer {
                        override suspend fun endpoint() = Endpoint("local://test", "local")
                        override suspend fun erase() { error("Keychain locked") }
                    }
                    val servers = Servers(prefs, embedded, prefs.credentials)
                    servers.onboardingComplete = true
                    assertFailsWith<IllegalStateException> { servers.reset() }
                    assertTrue(servers.onboardingComplete)
                }
            }
        }

        test("tailcat pairing stores the link in credentials and keeps the server on re pair") {
            with(it) {
                val prefs = MemoryPreferences()
                val servers = Servers(prefs, credentials = prefs.credentials, tailcat = forwarder)
                val pairing = servers.pairTailcat(invite, "Phone")
                assertEquals("111111", pairing.code)
                assertEquals(RemoteTransport.Tailcat, pairing.server.transport)
                assertNull(pairing.server.token)
                val first = servers.remember(pairing.server, "first", "home", "Kitchen") as Server.Remote
                servers.select(first)
                assertEquals("private-link-one", first.tailcatLink)
                link = "private-link-two"
                val updated = servers.remember(servers.pairTailcat(invite, "Phone").server, "second", "home", "New name") as Server.Remote
                assertEquals(first.key, updated.key)
                assertEquals("Kitchen", updated.name)
                assertEquals("private-link-two", updated.tailcatLink)
                assertEquals(updated, servers.current)
                assertEquals(listOf(updated), servers.all)
                assertFalse(prefs["servers"]!!.contains(invite))
                assertFalse(prefs["servers"]!!.contains("private-link"))
                assertFalse(prefs["servers"]!!.contains("second"))
                assertFalse(updated.toString().contains("private-link"))
                assertEquals(updated.tailcatLink, (servers.unpair(updated)).tailcatLink)
                val unpaired = servers.all.single() as Server.Remote
                assertNull(unpaired.token)
                assertEquals(updated.tailcatLink, unpaired.tailcatLink)
                servers.forget(unpaired)
                assertNull(prefs.credentials.read("${updated.key}.link"))
                assertNull(servers.current)
            }
        }

        test("tailcat pairing needs an invite and a code from the server") {
            with(it) {
                val prefs = MemoryPreferences()
                val servers = Servers(prefs, credentials = prefs.credentials, tailcat = forwarder)
                assertFailsWith<IllegalArgumentException> { servers.pairTailcat("tc" + "a".repeat(140), "Phone") }
                val missing = Servers(prefs, credentials = prefs.credentials, tailcat = object : TailcatForwarder by forwarder {
                    override suspend fun pair(invite: String, device: String) = TailcatPairing("link", "", "Mac")
                })
                assertFailsWith<IllegalStateException> { missing.pairTailcat(invite, "Phone") }
                assertTrue(servers.all.isEmpty())
            }
        }

        test("a server link invite is refused where pairing a device") {
            with(it) {
                val prefs = MemoryPreferences()
                val servers = Servers(prefs, credentials = prefs.credentials, tailcat = object : TailcatForwarder by forwarder {
                    override suspend fun pair(invite: String, device: String) = TailcatPairing("link", """{"link":"secret-code"}""", "Mac")
                })
                val error = assertFailsWith<IllegalStateException> { servers.pairTailcat(invite, "Phone") }
                assertTrue(error.message!!.contains("Link a Kinuvo Server"))
                assertFalse(error.toString().contains("secret-code"))
                assertTrue(servers.all.isEmpty())
            }
        }

        test("tailcat pairing is an additional choice") {
            with(it) {
                val info = pairingInfo("tailcat:opaque", PairingCode("123456", "2026-10-10T04:00:00Z", 8787, tailcatInvite = invite))
                assertEquals(Links.tailcatPair(invite), info.tailcatLink)
                assertEquals(emptyList(), info.bases)
            }
        }

        test("remembers paired servers and updates tokens") {
            with(it) {
                val prefs = MemoryPreferences()
                val servers = Servers(prefs, credentials = prefs.credentials)
                assertNull(servers.current)
                servers.select(servers.remember(Server.Remote("http://one:8787"), "old"))
                servers.remember(Server.Remote("http://two:8787"), "two")
                servers.remember(Server.Remote("http://one:8787"), "new")
                assertFalse(prefs["servers"]!!.contains("token"))
                val again = Servers(prefs, credentials = prefs.credentials)
                assertEquals(listOf(Server.Remote("http://two:8787", "two"), Server.Remote("http://one:8787", "new")), again.all)
                assertEquals(Server.Remote("http://one:8787", "new"), again.current)
            }
        }

        test("embedded is just another server", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val prefs = MemoryPreferences()
                    val servers = Servers(prefs, FakeEmbedded, prefs.credentials)
                    assertEquals(Server.Embedded, servers.current)
                    assertEquals(Endpoint("http://127.0.0.1:1", "local"), servers.endpoint(Server.Embedded))
                    assertEquals(Server.Embedded, servers.remember(Server.Embedded, "local"))
                    assertEquals(listOf(Server.Embedded), servers.all)

                    servers.select(servers.remember(Server.Remote("http://mini:8787"), "tok"))
                    assertEquals(Server.Remote("http://mini:8787", "tok"), servers.current)
                    servers.select(Server.Embedded)
                    assertNull(Servers(prefs, credentials = prefs.credentials).current, "embedded choice without an embedded server")
                }
            }
        }

        test("finds saved servers by server id") {
            with(it) {
                val prefs = MemoryPreferences()
                val servers = Servers(prefs, FakeEmbedded, prefs.credentials)
                val office = servers.remember(Server.Remote("http://office:8787"), "tok", "office")
                servers.remember(Server.Embedded, "local", "phone")
                assertEquals(office, servers.find("office"))
                assertEquals(Server.Embedded, servers.find("phone"))
                assertNull(servers.find("other"))
                assertNull(Servers(prefs, credentials = prefs.credentials).find("phone"))
            }
        }

        test("remembers last view per Server") {
            with(it) {
                val prefs = MemoryPreferences()
                val servers = Servers(prefs, credentials = prefs.credentials)
                val home = servers.remember(Server.Remote("http://home:8787"), "a", "home")
                val office = servers.remember(Server.Remote("http://office:8787"), "b", "office")
                servers.select(home)
                servers.lastView = LastView(AgentId("work"), SessionId("s1"))
                assertEquals(LastView(AgentId("work"), SessionId("s1")), Servers(prefs, credentials = prefs.credentials).lastView)
                servers.select(office)
                assertNull(servers.lastView)
                servers.select(home)
                assertEquals(LastView(AgentId("work"), SessionId("s1")), servers.lastView)
            }
        }

        test("merges server identity and preserves the local alias") {
            with(it) {
                val prefs = MemoryPreferences()
                val servers = Servers(prefs, credentials = prefs.credentials)
                val lan = servers.remember(Server.Remote("http://192.168.1.2:8787"), "first", "home", "Mac mini") as Server.Remote
                servers.rename(lan, "Kitchen")
                val vpn = servers.remember(Server.Remote("https://home.ts.net:443"), "second", "home", "Mac mini")
                assertEquals(listOf(Server.Remote("https://home.ts.net:443", "second", "Kitchen", "home")), servers.all)
                servers.select(vpn)
                servers.lastView = LastView(AgentId("work"), SessionId("s1"))
                servers.forget(vpn as Server.Remote)
                assertNull(servers.current)
                assertNull(servers.lastView)
                assertEquals(emptyList(), servers.all)
            }
        }

        test("keeps server aliases when unpaired") {
            with(it) {
                val prefs = MemoryPreferences()
                val servers = Servers(prefs, credentials = prefs.credentials)
                val server = servers.remember(Server.Remote("http://home:8787"), "new", "home", "Mac mini") as Server.Remote
                assertEquals("home", server.serverId)
                assertEquals("Mac mini", server.label)
                val renamed = servers.rename(server, "  Office  ")
                assertEquals("Office", servers.unpair(renamed).name)
                assertNull((servers.all.single() as Server.Remote).token)
                assertEquals("home:8787", servers.rename(renamed, " ").label)
                assertNull((servers.remember(server, "next", "home", "Mac mini") as Server.Remote).name)
            }
        }

        test("pairing addresses prefer the connected host and exclude loopback") {
            with(it) {
                val code = PairingCode("123456", "2026-10-10T04:00:00Z", 8787, listOf("192.168.1.2"))
                assertEquals(listOf("https://home.ts.net:443", "http://192.168.1.2:8787"), pairingInfo("https://home.ts.net:443", code).bases)
                assertEquals(listOf("http://192.168.1.2:8787"), pairingInfo("http://127.0.0.1:8787", code).bases)
                assertEquals(listOf("http://192.168.1.2:8787"), pairingInfo("http://[::1]:8787", code).bases)
                assertEquals(listOf("http://[2001:db8::1]:8787"), pairingInfo("local:test", code.copy(addresses = listOf("2001:db8::1"))).bases)
                val servers = MemoryPreferences().let { Servers(it, credentials = it.credentials) }
                servers.setPairingBase("home", "http://192.168.1.2:8787")
                assertEquals("http://192.168.1.2:8787", servers.pairingBase("home"))
            }
        }
    }
}
