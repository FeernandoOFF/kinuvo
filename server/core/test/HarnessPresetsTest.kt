package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.execution.*
import kinuvo.server.Tolerance
import kotlin.test.*

// The mode values each adapter offers, from claude-agent-acp `session-mode.ts` (buildAvailableModes) and codex-acp `AgentMode.ts` (AgentMode.all).
private val ClaudeModes = arrayOf("default", "acceptEdits", "plan", "auto", "bypassPermissions")
private val CodexModes = arrayOf("read-only", "workspace-write", "agent", "agent-full-access")

private fun modes(vararg ids: String) = listOf(HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, ids.map { HarnessOptionValue(it, it) }))

val HarnessPresetsTest by testSuite {
    val claude = HarnessPresetSpecs.first { it.id == "claude-code" }.connection()
    val codex = HarnessConnection("mine", "My Codex", ExecutionConnection.Acp(listOf("/opt/bin/codex-acp")))

    test("presets have unique ids and binaries") {
        assertEquals(HarnessPresetSpecs.size, HarnessPresetSpecs.map { it.id }.toSet().size)
        assertEquals(HarnessPresetSpecs.size, HarnessPresetSpecs.map { it.binary }.toSet().size)
    }

    test("a Risk tolerance picks its mode") {
        val all = modes(*ClaudeModes)
        assertEquals("default", riskOption(claude, all, Tolerance.Default))
        assertEquals("acceptEdits", riskOption(claude, all, Tolerance.Relaxed))
        assertEquals("bypassPermissions", riskOption(claude, all, Tolerance.Full))
        assertEquals("agent-full-access", riskOption(codex, modes(*CodexModes), Tolerance.Full))
        assertEquals("read-only", riskOption(codex, modes(*CodexModes), Tolerance.Default))
        assertEquals("workspace-write", riskOption(codex, modes(*CodexModes), Tolerance.Relaxed))
    }

    test("a mode's tolerance is known only for mapped preset modes") {
        assertEquals(Tolerance.Full, modeTolerance(claude, "bypassPermissions"))
        assertEquals(Tolerance.Relaxed, modeTolerance(codex, "workspace-write"))
        assertNull(modeTolerance(claude, "auto"))
        assertEquals(Tolerance.Default, modeTolerance(claude, "plan"))
        assertNull(modeTolerance(HarnessConnection("x", "X", ExecutionConnection.Acp(listOf("other"))), "default"))
    }

    test("lowering tolerance clamps a looser mode and keeps safe ones") {
        val all = modes(*ClaudeModes)
        assertEquals(mapOf("mode" to "default", "effort" to "high"), clampModes(claude, all, mapOf("mode" to "bypassPermissions", "effort" to "high"), Tolerance.Default))
        assertEquals(mapOf("mode" to "plan"), clampModes(claude, all, mapOf("mode" to "plan"), Tolerance.Default))
        assertEquals(mapOf("mode" to "default"), clampModes(claude, all, mapOf("mode" to "acceptEdits"), Tolerance.Strict))
        assertEquals(mapOf("mode" to "read-only"), clampModes(codex, modes(*CodexModes), mapOf("mode" to "agent"), Tolerance.Strict))
        assertTrue(modeAllowed(claude, "auto", Tolerance.Full))
        assertFalse(modeAllowed(claude, "auto", Tolerance.Relaxed))
    }

    test("a missing mode falls back to a stricter one, never a looser one") {
        assertEquals("acceptEdits", riskOption(claude, modes("default", "acceptEdits"), Tolerance.Full))
        assertEquals("read-only", riskOption(codex, modes("read-only", "agent-full-access"), Tolerance.Relaxed))
        assertNull(riskOption(claude, modes("acceptEdits", "bypassPermissions"), Tolerance.Default))
    }

    test("presets are found by binary or npx package") {
        fun found(vararg command: String) = presetFor(HarnessConnection("x", "X", ExecutionConnection.Acp(command.toList())))?.id
        assertEquals("codex", found("C:\\npm\\codex-acp.exe"))
        assertEquals("claude-code", found("claude-agent-acp.cmd"))
        assertEquals("codex", found("npx", "-y", "@agentclientprotocol/codex-acp@2.11.0"))
        assertEquals("claude-code", found("/usr/bin/npx", "@agentclientprotocol/claude-agent-acp"))
        assertNull(found("npx", "-y", "@agentclientprotocol/codex-acpx"))
    }

    test("strict, unknown harnesses and harnesses without modes ask") {
        assertNull(riskOption(claude, modes(*ClaudeModes), Tolerance.Strict))
        assertNull(riskOption(codex, modes(*CodexModes), Tolerance.Strict))
        assertNull(riskOption(HarnessConnection("x", "X", ExecutionConnection.Acp(listOf("other-acp"))), modes("default"), Tolerance.Full))
        assertNull(riskOption(claude, emptyList(), Tolerance.Full))
    }
}
