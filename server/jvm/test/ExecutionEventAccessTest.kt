package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.execution.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.io.files.Path
import kotlin.test.*

private class ExecutionEventAccessTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val ExecutionEventAccessTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ExecutionEventAccessTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("execution catalog events require management access") {
            with(it) {
                val dir = temporaryDirectories.create("kinuvo-execution-access").toFile()
                val server = JvmServerHost(JvmAgentRuntime(home = Path(dir.path)))
                var manager: KinuvoClient? = null
                var device: KinuvoClient? = null
                try {
                    val port = server.start("127.0.0.1", 0, schedule = false)
                    val admin = KinuvoClient("ws://127.0.0.1:$port/ws", "manager", pairingCode = server.auth.pairing(false, true)!!.code)
                    manager = admin
                    admin.connect()
                    val restricted = KinuvoClient("ws://127.0.0.1:$port/ws", "device", pairingCode = server.auth.pairing(false, false)!!.code)
                    device = restricted
                    restricted.connect()
                    assertFails { restricted.call(ExecutionOperations.Catalog, Unit) }
                    supervisorScope {
                        val allowed = async(start = CoroutineStart.UNDISPATCHED) { admin.events(Api.ExecutionCatalogChanged).first() }
                        val forbidden = async(start = CoroutineStart.UNDISPATCHED) { restricted.events(Api.ExecutionCatalogChanged).first() }
                        admin.call(ExecutionOperations.SaveConnection, HarnessConnection("private", "Private", ExecutionConnection.Acp(listOf("private-command", "private-argument"))))
                        assertEquals("private", withTimeout(5_000) { allowed.await() }.connections.single().config.id)
                        assertNull(withTimeoutOrNull(200) { forbidden.await() })
                        forbidden.cancelAndJoin()
                    }
                } finally { device?.close(); manager?.close(); server.stop(); dir.deleteRecursively() }
            }
        }
    }
}
