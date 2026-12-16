@file:RealTime

package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.protocol.execution.SaveRemoteLink
import kinuvo.protocol.session.SessionId
import kinuvo.server.execution.RemoteSecrets
import kinuvo.server.execution.remoteLinks
import kinuvo.server.plugin.sha256
import kinuvo.server.storage.KinuvoDatabase
import kinuvo.testing.RealTime
import kotlinx.coroutines.Dispatchers
import kotlinx.io.files.Path
import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.*

@OptIn(ExperimentalPathApi::class)
val RemoteGatewayPersistenceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("grants reopen from Room with hashes only and legacy grants are ignored") {
        val directory = Files.createTempDirectory("kinuvo-remote-grants")
        try {
            val home = Path(directory.toString())
            val file = directory.resolve(KinuvoDatabase.FILE_NAME).toString()
            val secretsFile = directory.resolve("execution-links-private.json")
            Files.writeString(secretsFile, """{"links":[{"id":"outbound","url":"https://example.com","token":"outbound-token"}],"tunnels":[{"id":"outbound","link":"tunnel-secret"}],"grants":[{"id":"legacy","token":"legacy-token","agentIds":["a"]}],"sessions":[{"token":"legacy-token","agentId":"a","sessionId":"legacy-session"}]}""")
            val agent = AgentId("a")
            val session = SessionId("s")
            var now = 1L
            val token: String
            KinuvoDatabase.open(file, Dispatchers.IO).use { database ->
                val links = remoteLinks(home) { now }
                links.load(database)
                assertNull(links.exposure("legacy-token"))
                assertTrue(links.grants().isEmpty())
                assertFalse(links.owns("legacy-token", agent, SessionId("legacy-session")))
                assertEquals("outbound-token", links.link("outbound").token)
                assertEquals("tunnel-secret", links.tunnel("outbound"))
                token = links.grant(ExposureGrant("friend", setOf(agent), 100))
                links.claim(token, agent, session)
                assertEquals(sha256(token.encodeToByteArray()).toHexString(), database.executionGrants.all().single().tokenSha256)
                links.save(SaveRemoteLink("other", "https://other.example.com", "other-outbound-token"))
                val saved = ProtocolJson.decodeFromString(RemoteSecrets.serializer(), Files.readString(secretsFile))
                assertEquals(2, saved.links.size)
                assertEquals("tunnel-secret", saved.tunnels.single().link)
                assertFalse(Files.readString(secretsFile).contains(token))
            }
            Files.list(directory).use { files ->
                files.filter { Files.isRegularFile(it) }.forEach { assertFalse(Files.readAllBytes(it).toString(Charsets.ISO_8859_1).contains(token), it.toString()) }
            }
            KinuvoDatabase.open(file, Dispatchers.IO).use { database ->
                val links = remoteLinks(home) { now }
                links.load(database)
                val identity = links.grant("friend")!!.identity
                assertTrue(links.owns(token, agent, session))
                now = 100
                assertNull(links.exposure(token))
                assertFalse(links.owns(token, agent, session))
                val renewed = links.rotate("friend", 200)
                assertEquals(identity, links.grant("friend")!!.identity)
                assertTrue(links.owns(renewed, agent, session))
                links.revoke("friend")
                val fresh = links.grant(ExposureGrant("friend", setOf(agent), 300))
                assertNotEquals(identity, links.grant("friend")!!.identity)
                assertFalse(links.owns(fresh, agent, session))
                assertEquals("outbound-token", links.link("outbound").token)
                assertEquals("tunnel-secret", links.tunnel("outbound"))
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
