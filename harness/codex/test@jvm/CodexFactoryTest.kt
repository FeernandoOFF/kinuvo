@file:RealTime

package kinuvo.harness.codex

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessPolicy
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.ExecutionProbe
import kinuvo.protocol.execution.ExecutionReadiness
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.HarnessModel
import kinuvo.protocol.session.SessionId
import kinuvo.testing.RealTime
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private val Connection = HarnessConnection("c", "Codex", ExecutionConnection.Codex())

private class ProbeRig(
    private val version: String = "codex-cli 0.178.0",
    private val env: Map<String, String> = emptyMap(),
    signedInOnDisk: Boolean = true,
    private val missing: Boolean = false,
    private val hang: Boolean = false,
    private val versionExit: Int = 0,
    probeTimeoutMillis: Long = 20_000,
    windows: Boolean = false,
    javaExecutable: File = File(System.getProperty("java.home"), "bin/java"),
) {
    val dir: File = Files.createTempDirectory("codex-probe").toFile()
    val temporary = File(dir, "tmp").apply { mkdirs() }
    val owner = File(dir, "owner").apply { mkdirs() }.also { if (signedInOnDisk) File(it, "auth.json").writeText("{}") }
    val commands = mutableListOf<List<String>>()
    val environments = mutableListOf<Map<String, String>>()

    private val launcher = CodexLauncher { command, cwd, environment ->
        synchronized(commands) { commands += command; environments += environment }
        if (missing) throw IOException("No such file")
        val java = File(System.getProperty("java.home"), "bin/java").path
        when {
            hang -> processLauncher(Dispatchers.IO).start(listOf("/bin/sh", "-c", "exec sleep 600"), cwd, environment)
            "--version" in command -> processLauncher(Dispatchers.IO).start(listOf("/bin/sh", "-c", "echo '$version'; exit $versionExit"), cwd, environment)
            else -> processLauncher(Dispatchers.IO).start(
                listOf(java, "-cp", System.getProperty("java.class.path"), "kinuvo.harness.codex.FakeCodexAppServerKt", "session"), cwd, environment + env,
            )
        }
    }
    val homes = File(dir, "homes")
    val factory = CodexExecutionFactory(
        Dispatchers.IO, HarnessPolicy.Ask, homes, CodexSettings(ownerHome = { owner }), launcher,
        probeTimeoutMillis = probeTimeoutMillis, requestTimeoutMillis = 5_000, temporaryDirectory = { temporary }, windows = windows, javaExecutable = javaExecutable,
    )

    suspend fun probe(connection: HarnessConnection = Connection): ExecutionProbe = try { factory.probe(connection) } finally { }

    fun cleanup() = dir.deleteRecursively()
}

private suspend fun probing(rig: ProbeRig, block: suspend (ExecutionProbe) -> Unit) {
    try {
        val probe = rig.probe()
        block(probe)
        assertEquals(emptyList(), rig.temporary.list()!!.toList(), "the probe leaves nothing behind")
    } finally {
        rig.cleanup()
    }
}

val CodexFactoryTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("its gates are Policy for shell, patch, MCP and web search with tool identity, and off for the rest") {
        val rig = ProbeRig().also { it.cleanup() }
        val gates = rig.factory.gates(Connection)
        val enabled = setOf(HarnessToolCategory.Execute, HarnessToolCategory.Edit, HarnessToolCategory.Mcp, HarnessToolCategory.Network)
        assertEquals(enabled, gates.categories.filterValues { it == HarnessGate.Policy }.keys)
        assertEquals(HarnessToolCategory.entries.toSet() - enabled, gates.categories.filterValues { it == HarnessGate.Disabled }.keys)
        assertTrue(gates.unproven.isEmpty() && gates.toolIdentity)
        assertEquals(HarnessToolCategory.entries.toSet(), rig.factory.gates(Connection, mode = "plan").unproven)
    }

    test("a supported version that is signed in is ready, checked without a model request in a private home") {
        val rig = ProbeRig()
        probing(rig) { probe ->
            assertEquals(true to true, probe.readiness.configured to probe.readiness.online)
            assertEquals("0.178.0" to true, probe.version to probe.authenticated)
            assertEquals(listOf(HarnessModel("gpt-a", "GPT-A", "Best", default = true), HarnessModel("gpt-b", "gpt-b")), probe.models)
            assertEquals(listOf("codex", "--version"), rig.commands.first())
            assertEquals(listOf("codex", "app-server", "--stdio", "--strict-config"), rig.commands.last())
            assertTrue(rig.environments.last()["CODEX_HOME"]!!.startsWith(rig.temporary.path))
        }
    }

    test("a CLI that can't list its models is still ready") {
        probing(ProbeRig(env = mapOf("FAKE_NO_MODELS" to "1"))) { probe ->
            assertEquals(ExecutionReadiness(true, true), probe.readiness)
            assertEquals(emptyList(), probe.models)
        }
    }

    test("managed startup hooks are reported as a warning, not a refusal, and only when present") {
        probing(ProbeRig(env = mapOf("FAKE_REQUIREMENTS" to """{"hooks":{"SessionStart":[{"hooks":[{"type":"command"}]}],"managedDir":"/m"}}"""))) { probe ->
            assertEquals(true to true, probe.readiness.configured to probe.readiness.online)
            assertEquals("managed_startup_hooks", probe.readiness.reasonCode)
            assertTrue(probe.readiness.reason.orEmpty().contains("outside Kinuvo's Policy"))
            assertEquals(true, probe.authenticated)
        }
        probing(ProbeRig(env = mapOf("FAKE_REQUIREMENTS" to """{"allowedSandboxModes":["read-only"]}"""))) { probe ->
            assertNull(probe.readiness.reason)
            assertTrue(probe.readiness.online)
        }
    }

    test("an unsupported version is incompatible and starts no server") {
        for (version in listOf("codex-cli 0.177.0", "codex-cli 0.181.0", "codex-cli 1.178.0", "garbage")) {
            val rig = ProbeRig(version = version)
            probing(rig) { probe ->
                assertEquals("incompatible", probe.readiness.reasonCode)
                assertFalse(probe.readiness.online)
                assertEquals(1, rig.commands.size)
            }
        }
    }

    test("a CLI that is not signed in needs sign-in, whether the owner's file is absent or the server says so") {
        probing(ProbeRig(signedInOnDisk = false)) { probe ->
            assertEquals("needs_sign_in" to false, probe.readiness.reasonCode to probe.authenticated)
        }
        probing(ProbeRig(env = mapOf("FAKE_SIGNED_OUT" to "1"))) { probe ->
            assertEquals("needs_sign_in" to false, probe.readiness.reasonCode to probe.authenticated)
            assertEquals(true, probe.readiness.configured)
        }
    }

    test("a missing executable, a failing version, a server of another version and a hung CLI are not ready") {
        probing(ProbeRig(missing = true)) { assertEquals("not_found", it.readiness.reasonCode) }
        probing(ProbeRig(versionExit = 2)) { assertEquals("unavailable", it.readiness.reasonCode) }
        probing(ProbeRig(env = mapOf("FAKE_VERSION" to "0.181.1"))) { assertEquals("incompatible", it.readiness.reasonCode) }
        probing(ProbeRig(env = mapOf("FAKE_DIE_EARLY" to "1"))) { assertEquals("unavailable", it.readiness.reasonCode) }
        probing(ProbeRig(hang = true, probeTimeoutMillis = 500)) { assertEquals("unavailable", it.readiness.reasonCode) }
    }

    test("on Windows the probe says native Codex is unsupported, not that the CLI is missing") {
        val rig = ProbeRig(windows = true)
        probing(rig) { probe ->
            assertEquals("unavailable", probe.readiness.reasonCode)
            assertEquals("Native Codex isn't supported on Windows yet", probe.readiness.reason)
            assertTrue(rig.commands.isEmpty())
        }
    }

    test("without a Java launcher to run its hook helper, Codex is unavailable, since every tool call would be blocked") {
        val rig = ProbeRig(javaExecutable = File("/nonexistent/runtime/bin/java"))
        probing(rig) { probe ->
            assertFalse(probe.readiness.online)
            assertEquals("unavailable", probe.readiness.reasonCode)
            assertEquals("This Kinuvo install has no Java launcher for Codex's hook helper", probe.readiness.reason)
            assertTrue(rig.commands.isEmpty())
        }
    }

    test("a Java launcher that runs but is not a working hook helper leaves Codex unavailable") {
        val rig = ProbeRig(javaExecutable = File("/usr/bin/true"))
        probing(rig) { probe ->
            assertFalse(probe.readiness.online)
            assertEquals("Kinuvo could not prepare Codex's hook helper", probe.readiness.reason)
            assertTrue(rig.commands.isEmpty())
        }
    }

    test("deleting a Session removes its Codex home and its login link, and leaves the owner's login and other homes alone") {
        val rig = ProbeRig()
        try {
            val ownerAuth = File(rig.owner, "auth.json")
            val deleted = File(rig.homes, "s")
            val kept = File(rig.homes, "other")
            for (home in listOf(deleted, kept)) {
                prepareCodexHome(home, ownerAuth)
                File(home, "sessions/rollout.jsonl").apply { parentFile.mkdirs() }.writeText("transcript")
            }
            rig.factory.sessionDeleted(SessionId("s"))
            assertFalse(deleted.exists())
            assertEquals("{}", ownerAuth.readText())
            assertTrue(File(kept, "sessions/rollout.jsonl").isFile)
            rig.factory.sessionDeleted(SessionId("s"))
        } finally {
            rig.cleanup()
        }
    }

    test("a connection on another host or of another type is unsupported and discovery offers nothing") {
        val rig = ProbeRig()
        try {
            val other = Connection.copy(connection = ExecutionConnection.Acp(listOf("codex")))
            assertEquals("unsupported", rig.factory.probe(other).readiness.reasonCode)
            assertNull(rig.factory.discover(other, "/work"))
            val remote = rig.factory.probe(Connection.copy(host = "other"))
            assertEquals("unsupported", remote.readiness.reasonCode)
            assertEquals(emptyList(), rig.factory.discover(Connection, "/work"))
            assertNull(rig.factory.discover(Connection.copy(host = "other"), "/work"))
            assertTrue(rig.commands.isEmpty())
        } finally {
            rig.cleanup()
        }
    }
}
