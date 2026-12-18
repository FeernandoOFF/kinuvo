package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.execution.*
import kinuvo.harness.HarnessGates
import kotlin.test.*

// The mode values each adapter offers, from claude-agent-acp `session-mode.ts` (buildAvailableModes) and codex-acp `AgentMode.ts` (AgentMode.all).
private val ClaudeModes = arrayOf("default", "acceptEdits", "plan", "auto", "bypassPermissions")
private val CodexModes = arrayOf("read-only", "workspace-write", "agent", "agent-full-access")

private fun modes(vararg ids: String) = listOf(HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, ids.map { HarnessOptionValue(it, it) }))

val HarnessPresetsTest by testSuite {
    test("presets have unique ids and binaries") {
        assertEquals(HarnessPresetSpecs.size, HarnessPresetSpecs.map { it.id }.toSet().size)
        assertEquals(HarnessPresetSpecs.size, HarnessPresetSpecs.map { it.binary }.toSet().size)
    }

    test("bypass and unproven modes never qualify even under Full") {
        assertFalse(modeAllowed("bypassPermissions", HarnessGates.BuiltIn))
        assertFalse(modeAllowed("agent-full-access", HarnessGates.BuiltIn))
        for (mode in ClaudeModes + CodexModes) assertFalse(modeAllowed(mode, HarnessGates.Unproven))
    }

    test("only modes preserving every gate are offered") {
        assertTrue(modeAllowed("gated", HarnessGates.BuiltIn))
        assertEquals(mapOf("effort" to "high"), clampModes(modes(*ClaudeModes), mapOf("mode" to "acceptEdits", "effort" to "high")) { HarnessGates.Unproven })
    }

    test("presets are found by binary or npx package") {
        fun found(vararg command: String) = presetFor(HarnessConnection("x", "X", ExecutionConnection.Acp(command.toList())))?.id
        assertEquals("codex", found("C:\\npm\\codex-acp.exe"))
        assertEquals("claude-code", found("claude-agent-acp.cmd"))
        assertEquals("codex", found("npx", "-y", "@agentclientprotocol/codex-acp@2.11.0"))
        assertEquals("claude-code", found("/usr/bin/npx", "@agentclientprotocol/claude-agent-acp"))
        assertNull(found("npx", "-y", "@agentclientprotocol/codex-acpx"))
    }

}
