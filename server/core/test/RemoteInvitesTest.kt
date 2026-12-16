package kinuvo.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.device.TailcatPayload
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.execution.ExposureGrant
import kinuvo.protocol.runtime.Credential
import kinuvo.server.devices.PeerRegistry
import kinuvo.server.execution.RemoteInvites
import kinuvo.server.plugin.TailcatInvite
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.io.files.Path
import kotlin.test.*

private class PreparedRemoteInvite : TailcatInvite {
    override val text = "kinuvo1:prepared-invite-code"
    override val expiresAt = 600L
    override var open = true
        private set
    override fun close() { open = false }
}

private class RemoteInvitePeers : PeerRegistry by RecordingHost().auth {
    var prepare: (String) -> TailcatInvite? = { PreparedRemoteInvite() }
    var token = ""
    override fun tailcatInvite(code: String, payload: String, ttlSeconds: Int, bound: Set<String>): TailcatInvite? {
        token = requireNotNull(ProtocolJson.decodeFromString(TailcatPayload.serializer(), payload).link)
        return prepare(token)
    }
}

val RemoteInvitesTest by testSuite(testConfig = TestConfig.testScope(true)) {
    for (throws in listOf(false, true)) test("${if (throws) "throwing" else "offline"} invite preserves the credential and its streams") {
        with(testScope) {
            inMemoryDatabase(Path("unused")).use { database ->
                val links = testRemoteLinks(database = database)
                val agents = setOf(AgentId("a"))
                links.grant(ExposureGrant("friend", agents))
                val peers = RemoteInvitePeers()
                val previous = PreparedRemoteInvite()
                peers.prepare = { previous }
                val invites = RemoteInvites(links, peers)
                assertNotNull(invites.invite("friend"))
                val token = peers.token
                val credential = Credential(token)
                val host = RecordingHost().also { host -> host.resolve = { c -> links.exposure(c.value)?.let { setOf(Capability.Link) } } }
                val clients = GatewayClients(host, backgroundScope, { 0L }, ids())
                val attached = clients.attach(credential, "linked")
                val streams = listOf("linked", "other").map { clients.events(emptySet(), false, credential, it).produceIn(backgroundScope) }
                val changes = backgroundScope.launch { links.credentialChanges.collect { clients.invalidate() } }
                runCurrent()
                try {
                    peers.prepare = { candidate ->
                        assertNull(links.exposure(candidate))
                        if (throws) error("Tunnel disappeared") else null
                    }
                    if (throws) assertFailsWith<IllegalStateException> { invites.invite("friend") }
                    else assertNull(invites.invite("friend"))
                    runCurrent()
                    clients.invalidate()
                    runCurrent()
                    assertEquals(agents, links.exposure(token))
                    assertNull(links.exposure(peers.token))
                    assertTrue(previous.open)
                    assertEquals(true to null, clients.presence(credential, "linked"))
                    streams.forEach { assertFalse(it.tryReceive().isClosed) }
                } finally {
                    changes.cancel()
                    streams.forEach { it.cancel() }
                    attached.detach()
                }
            }
        }
    }

    test("failed rotation commit closes the prepared invite and preserves the old window") {
        val database = inMemoryDatabase(Path("unused"))
        try {
            val links = testRemoteLinks(database = database)
            val agents = setOf(AgentId("a"))
            links.grant(ExposureGrant("friend", agents))
            val peers = RemoteInvitePeers()
            val previous = PreparedRemoteInvite()
            peers.prepare = { previous }
            val invites = RemoteInvites(links, peers)
            assertNotNull(invites.invite("friend"))
            val token = peers.token
            val prepared = PreparedRemoteInvite()
            peers.prepare = { candidate ->
                assertNull(links.exposure(candidate))
                database.close()
                prepared
            }
            assertFailsWith<IllegalStateException> { invites.invite("friend") }
            assertFalse(prepared.open)
            assertTrue(previous.open)
            assertEquals(agents, links.exposure(token))
            assertNull(links.exposure(peers.token))
        } finally {
            if (database.isOpen) database.close()
        }
    }

    test("successful invite commits its credential before replacing the old window") {
        inMemoryDatabase(Path("unused")).use { database ->
            val links = testRemoteLinks(database = database)
            val agents = setOf(AgentId("a"))
            val oldToken = links.grant(ExposureGrant("friend", agents))
            val peers = RemoteInvitePeers()
            val previous = PreparedRemoteInvite()
            peers.prepare = { previous }
            val invites = RemoteInvites(links, peers)
            assertNotNull(invites.invite("friend"))
            val token = peers.token
            assertNull(links.exposure(oldToken))
            val prepared = PreparedRemoteInvite()
            peers.prepare = { candidate ->
                assertEquals(agents, links.exposure(token))
                assertNull(links.exposure(candidate))
                assertTrue(previous.open)
                prepared
            }
            assertNotNull(invites.invite("friend"))
            assertFalse(previous.open)
            assertTrue(prepared.open)
            assertNull(links.exposure(token))
            assertEquals(agents, links.exposure(peers.token))
        }
    }
}
