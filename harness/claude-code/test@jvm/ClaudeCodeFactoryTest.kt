@file:RealTime

package kinuvo.harness.claudecode

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.harness.ExecutionSink
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessSink
import kinuvo.harness.SessionBinding
import kinuvo.protocol.execution.ExecutionSnapshot
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.SupervisorJob
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessVerdict
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionReadiness
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.HarnessModel
import kinuvo.testing.RealTime
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val HANG = listOf("/bin/sh", "-c", "exec sleep 600")

private val DenyAll = HarnessPolicy { _, _, _, _ -> HarnessVerdict.Deny("Not allowed") }

private fun CoroutineScope.binding() = SessionBinding.of(
    SessionId("s"),
    object : ExecutionSink {
        override suspend fun publish(event: AgentEvent) {}
        override suspend fun commit(entries: List<SessionEntry>) {}
    },
    HarnessSink { }, { _, _ -> }, this, initial = ExecutionSnapshot(SessionId("s")),
)

private fun connection(connection: ExecutionConnection = ExecutionConnection.ClaudeCode(), host: String? = null) = HarnessConnection("c", "Claude", connection, host)

private class ProbeRig(
    version: String = "2.1.341 (Claude Code)",
    auth: String = """{"loggedIn":true,"email":"owner@example.com"}""",
    private val env: Map<String, String> = emptyMap(),
    private val missing: Boolean = false,
    private val handshake: List<String>? = null,
    probeTimeoutMillis: Long = 15_000,
) {
    val directories = mutableListOf<String?>()
    val handshakes = mutableListOf<Process>()
    val launches = mutableListOf<List<String>>()
    private val script = mapOf("--version" to version, "auth" to auth)
    val factory = ClaudeCodeExecutionFactory(Dispatchers.IO, DenyAll, launcher = { command, cwd, environment ->
        launches += command
        directories += cwd
        if (missing) throw IOException("No such file")
        val key = command.getOrNull(1)
        val canned = script[key]
        if (canned != null) processLauncher(Dispatchers.IO).start(listOf("/bin/sh", "-c", "printf '%s' \"\$0\"", canned), cwd, environment)
        else if (handshake != null) processLauncher(Dispatchers.IO).start(handshake, cwd, environment).also { handshakes += it }
        else processLauncher(Dispatchers.IO).start(
            listOf(File(System.getProperty("java.home"), "bin/java").path, "-cp", System.getProperty("java.class.path"), "kinuvo.testing.claudecode.FakeClaudeCliKt"),
            cwd, environment + env,
        )
    }, probeTimeoutMillis = probeTimeoutMillis)
}

val ClaudeCodeFactoryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("gates are proven only for a plain local Claude Code connection in the default mode") {
        val factory = ClaudeCodeExecutionFactory(Dispatchers.IO, DenyAll)
        val gates = factory.gates(connection())
        assertTrue(gates.toolIdentity && gates.unproven.isEmpty())
        assertEquals(HarnessGates.Unproven, factory.gates(connection(ExecutionConnection.Acp(listOf("claude")))))
        assertEquals(HarnessGates.Unproven, factory.gates(connection(host = "elsewhere")))
        assertEquals(HarnessGates.Unproven, factory.gates(connection(), mode = "plan"))
        assertEquals(HarnessGate.Disabled, gates.categories.values.single { it == HarnessGate.Disabled })
    }

    test("discover offers no options and open refuses another connection type") {
        val factory = ClaudeCodeExecutionFactory(Dispatchers.IO, DenyAll)
        assertEquals(emptyList(), factory.discover(connection(), "/work"))
        assertNull(factory.discover(connection(ExecutionConnection.Acp(listOf("claude"))), "/work"))
        assertFailsWith<IllegalArgumentException> { factory.open(connection(ExecutionConnection.Acp(listOf("claude"))), AgentRegistration(AgentId("a"), "A", "c", cwd = "/work"), CoroutineScope(SupervisorJob()).binding()) }
    }

    test("a probe of a supported, signed-in CLI is ready, runs in a throwaway folder and sends no prompt") {
        val rig = ProbeRig()
        val probe = rig.factory.probe(connection())
        assertEquals(ExecutionReadiness(true, true), probe.readiness)
        assertEquals("2.1.341", probe.version)
        assertEquals(true, probe.authenticated)
        assertEquals(listOf(HarnessModel("opus", "Opus 5.6", "For complex work", default = true), HarnessModel("claude-opus-5-5", "Opus 5.5", older = true)), probe.models)
        assertTrue(rig.directories.all { it != null && !File(it).exists() })
        assertTrue(rig.directories.toSet().size == 1)
    }

    test("a missing executable is not found") {
        assertEquals("not_found", ProbeRig(missing = true).factory.probe(connection()).readiness.reasonCode)
    }

    test("an unsupported version is incompatible") {
        for (version in listOf("9.9.9", "2.1.340", "2.2.0", "2.1.x"))
            assertEquals("incompatible", ProbeRig(version = "$version (Claude Code)").factory.probe(connection()).readiness.reasonCode)
    }

    test("a later patch of the supported line is ready") {
        val probe = ProbeRig(version = "2.1.357 (Claude Code)").factory.probe(connection())
        assertEquals("2.1.357" to null, probe.version to probe.readiness.reasonCode)
    }

    test("a CLI whose hooks or settings differ from the profile is incompatible") {
        assertEquals("incompatible", ProbeRig(env = mapOf("FAKE_LISTING" to "extra")).factory.probe(connection()).readiness.reasonCode)
        assertEquals("incompatible", ProbeRig(env = mapOf("FAKE_SETTINGS" to "env")).factory.probe(connection()).readiness.reasonCode)
        assertEquals("incompatible", ProbeRig(env = mapOf("FAKE_NO_HOOKS" to "1")).factory.probe(connection()).readiness.reasonCode)
    }

    test("a signed-out CLI needs sign-in, and the reason carries no account details") {
        val probe = ProbeRig(auth = """{"loggedIn":false,"email":"owner@example.com"}""").factory.probe(connection())
        assertEquals("needs_sign_in", probe.readiness.reasonCode)
        assertEquals(false, probe.authenticated)
        assertTrue("owner@example.com" !in probe.readiness.reason.orEmpty())
    }

    test("unreadable sign-in status is unavailable") {
        assertEquals("unavailable", ProbeRig(auth = "not json").factory.probe(connection()).readiness.reasonCode)
    }

    test("a probe whose CLI never answers initialize times out and kills the process") {
        val rig = ProbeRig(handshake = HANG, probeTimeoutMillis = 500)
        assertEquals("unavailable", rig.factory.probe(connection()).readiness.reasonCode)
        assertTrue(rig.handshakes.single().waitFor(10, TimeUnit.SECONDS))
        assertTrue(rig.directories.all { it != null && !File(it).exists() })
    }

    test("a CLI that exits during the handshake is unavailable, not missing") {
        val rig = ProbeRig(handshake = listOf("/bin/sh", "-c", "exit 1"))
        assertEquals("unavailable", rig.factory.probe(connection()).readiness.reasonCode)
        assertTrue(rig.handshakes.single().waitFor(10, TimeUnit.SECONDS))
    }

    test("cancelling open while the CLI never answers initialize kills the process") {
        val processes = mutableListOf<Process>()
        val launched = CompletableDeferred<Unit>()
        val factory = ClaudeCodeExecutionFactory(Dispatchers.IO, DenyAll, launcher = { command, cwd, environment ->
            processLauncher(Dispatchers.IO).start(HANG, cwd, environment).also { processes += it; launched.complete(Unit) }
        })
        val scope = CoroutineScope(SupervisorJob())
        val opening = scope.launch { factory.open(connection(), AgentRegistration(AgentId("a"), "A", "c", cwd = File(System.getProperty("java.io.tmpdir")).absolutePath), scope.binding()) }
        withTimeout(10_000) { launched.await() }
        opening.cancelAndJoin()
        assertTrue(processes.single().waitFor(10, TimeUnit.SECONDS))
        scope.cancel()
    }

    test("a probe of another connection type is unsupported") {
        assertEquals("unsupported", ProbeRig().factory.probe(connection(ExecutionConnection.Acp(listOf("claude")))).readiness.reasonCode)
    }
}
