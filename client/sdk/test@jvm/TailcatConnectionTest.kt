package kinuvo.client

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.*
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.connection.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

val TailcatConnectionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("background SSE and POSTs share one HTTP forward and a drop reopens it") {
        var opened = 0
        var closed = 0
        val shared = SharedTailcatForwarder(object : TailcatForwarder {
            override val supported = true
            override suspend fun pair(invite: String, device: String): TailcatPairing = error("unused")
            override suspend fun open(link: String): TailcatForward {
                opened++
                return object : TailcatForward {
                    override val port = 1200 + opened
                    override suspend fun close() { closed++ }
                }
            }
        })
        val f = ClientHttpFixture()
        f.operation = { name, _ -> if (name == AgentOperations.List.name) "[]" else "{}" }
        val transport = f.transport().also { it.tailcat = TailcatHttpBase("secret", shared) }
        val client = f.client(transport, registerDeviceTools = false)
        client.setActive(false)
        try {
            withTimeout(5_000) {
                client.connect()
                val body = f.bodies.receive()
                client.call(AgentOperations.List, Unit)
                assertEquals(1, opened)
                assertEquals(0, closed)
                val initial = buildList { while (true) add(f.requests.tryReceive().getOrNull() ?: break) }
                assertTrue(initial.any { it.url.encodedPath == "/events" })
                assertTrue(initial.any { it.url.encodedPath.startsWith("/operations/") })
                assertTrue(initial.all { it.url.protocol.name == "http" && it.url.port == 1201 })
                body.close()
                f.bodies.receive()
                client.state.first { it is ConnectionState.Connected }
                assertEquals(2, opened)
                assertEquals(1, closed)
                client.call(DeviceOperations.Presence, PresenceParams(false))
                val next = buildList { while (true) add(f.requests.tryReceive().getOrNull() ?: break) }
                // Earlier requests on the first forward may still be recorded after it dropped.
                assertEquals(1202, next.last().url.port)
            }
        } finally { client.dispose(); f.close() }
        assertEquals(2, closed)
    }

    test("parallel clients share until the last closes and drops invalidate") {
        var opened = 0
        var closed = 0
        val pool = SharedTailcatForwarder(object : TailcatForwarder {
            override val supported = true
            override suspend fun pair(invite: String, device: String): TailcatPairing = error("unused")
            override suspend fun open(link: String): TailcatForward {
                opened++
                return object : TailcatForward {
                    override val port = opened
                    override suspend fun close() { closed++ }
                }
            }
        })
        val first = pool.open("secret")
        val second = pool.open("secret")
        assertEquals(1, opened)
        first.close()
        assertEquals(0, closed)
        second.invalidate()
        assertEquals(1, closed)
        val next = pool.open("secret")
        assertEquals(2, opened)
        second.close()
        assertEquals(1, closed)
        next.close()
        assertEquals(2, closed)
    }

    test("failed bootstrap invalidates and releases the HTTP lease") {
        var closed = 0
        val shared = SharedTailcatForwarder(object : TailcatForwarder {
            override val supported = true
            override suspend fun pair(invite: String, device: String): TailcatPairing = error("unused")
            override suspend fun open(link: String) = object : TailcatForward {
                override val port = 1234
                override suspend fun close() { closed++ }
            }
        })
        val f = ClientHttpFixture()
        f.bootstrap = { error("failed") }
        val client = f.client(f.transport().also { it.tailcat = TailcatHttpBase("secret", shared) })
        try { assertFailsWith<IllegalStateException> { client.connect() } }
        finally { client.dispose(); f.close() }
        assertEquals(1, closed)
    }
}
