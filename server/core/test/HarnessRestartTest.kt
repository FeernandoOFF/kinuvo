package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.rpc.serverRoutes
import kotlin.time.Duration.Companion.seconds
import kinuvo.testing.harness.awaitCondition
import kinuvo.server.devices.*
import kinuvo.harness.*
import kinuvo.server.execution.ExecutionRegistry
import kinuvo.protocol.device.*
import kinuvo.protocol.execution.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.test.*

val HarnessRestartTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("restart rechecks saved harnesses and isolates failures") {
        val configs = listOf("ready", "broken", "timeout").map { HarnessConnection(it, it, ExecutionConnection.Acp(listOf(it))) }
        val catalog = ExecutionCatalog(configs.map { HarnessConnectionStatus(it, ExecutionReadiness(true, true)) }, emptyList())
        val release = CompletableDeferred<Unit>()
        val probes = mutableListOf<String>()
        val lock = Mutex()
        val factory = object : ExecutionFactory {
            override fun gates(config: HarnessConnection, mode: String?) = HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })
            override suspend fun probe(config: HarnessConnection): ExecutionProbe {
                release.await()
                lock.withLock { probes += config.id }
                if (config.id == "broken") error("Command missing")
                if (config.id == "timeout") withTimeout(1) { awaitCancellation() }
                return ExecutionProbe(ExecutionReadiness(true, true))
            }
            override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession = error("Check must not start a Session")
        }
        val peers = object : PeerRegistry {
            override suspend fun authenticate(device: String, token: String?, pairingCode: String?) = "token"
            override fun toolDevices() = emptyList<ToolDevice>()
            override suspend fun setTools(token: String, tools: Set<DeviceToolKind>) = "device"
        }
        repeat(2) {
            val registry = ExecutionRegistry(catalog)
            val server = ServerRuntime(RuntimeFixture().runtime(), peers, serverRoutes(), executionRegistry = registry, executionFactory = factory, executionStorage = testExecutionRecovery(), inboxJournal = testInboxJournal())
            try {
                server.start()
                if (!release.isCompleted) assertTrue(registry.catalog().connections.all { it.readiness.reasonCode == "checking" })
                release.complete(Unit)
                awaitCondition("connection checks to finish", 5.seconds) { registry.catalog().connections.none { it.readiness.reasonCode == "checking" } }
                val statuses = registry.catalog().connections.associateBy { it.config.id }
                assertTrue(statuses.getValue("ready").readiness.online)
                assertFalse(statuses.getValue("broken").readiness.online)
                assertEquals("Command missing", statuses.getValue("broken").readiness.reason)
                assertEquals("unavailable", statuses.getValue("timeout").readiness.reasonCode)
                assertEquals("Harness check timed out", statuses.getValue("timeout").readiness.reason)
            } finally { server.close() }
        }
        assertEquals(2, probes.count { it == "ready" })
        assertEquals(2, probes.count { it == "broken" })
        assertEquals(2, probes.count { it == "timeout" })
    }
}
