package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.execution.*
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.*
import kotlin.test.*

val RemoteGatewayTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { Unit } asContextForEach {

        test("cleartext remote links persist and still validate addresses") {
            with(it) {
                var stored = RemoteSecrets()
                val links = testRemoteLinks(persist = { stored = it })
                val link = SaveRemoteLink("studio", "http://studio.example.com:8787", "code")
                links.save(link)
                assertEquals(link, testRemoteLinks(stored).link("studio"))
                assertFailsWith<IllegalArgumentException> { links.save(link.copy(url = "http://user:password@example.com")) }
                assertEquals(link, links.link("studio"))
            }
        }

        test("tunnel links keep their secret private and grants keep their phone") {
            with(it) {
                var saved = RemoteSecrets()
                val links = testRemoteLinks(persist = { saved = it })
                val link = links.saveTunnel("studio", "tunnel-secret", "code")
                assertTrue(link.url.startsWith("tailcat:"))
                assertEquals("tunnel-secret", testRemoteLinks(saved).tunnel("studio"))
                assertEquals(link, testRemoteLinks(saved).link("studio"))
                links.save(SaveRemoteLink("studio", "http://127.0.0.1:9999", "code"))
                assertNull(links.tunnel("studio"))

                val token = links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                links.bind(token, "nodekey:phone")
                assertEquals("nodekey:phone", links.grant("friend")!!.phone)
                assertEquals(setOf("nodekey:phone"), links.phones())
                links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                assertNull(links.grant("friend")!!.phone)
            }
        }

        test("secrets never enter catalog") {
            with(it) {
                var saved = RemoteSecrets()
                val links = testRemoteLinks(persist = { saved = it })
                val token = links.grant(ExposureGrant("friend", setOf(AgentId("agent"))))
                links.save(SaveRemoteLink("host", "http://127.0.0.1:9999", token))
                assertEquals(setOf(AgentId("agent")), links.exposure(token))
                assertFalse(ProtocolJson.encodeToString(ExecutionCatalog.serializer(), ExecutionCatalog(emptyList(), emptyList())).contains(token))
            }
        }
    }
}
