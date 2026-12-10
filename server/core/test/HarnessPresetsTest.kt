package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.execution.*
import kinuvo.server.Tolerance
import kotlin.test.*

private fun modes(vararg ids: String) = listOf(HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, ids.map { HarnessOptionValue(it, it) }))

val HarnessPresetsTest by testSuite {
    val claude = HarnessPresetSpecs.first { it.id == "claude-code" }.connection()
    val codex = HarnessConnection("mine", "My Codex", ExecutionConnection.Acp(listOf("/opt/bin/codex-acp")))

    test("presets have unique ids and binaries") {
        assertEquals(HarnessPresetSpecs.size, HarnessPresetSpecs.map { it.id }.toSet().size)
        assertEquals(HarnessPresetSpecs.size, HarnessPresetSpecs.map { it.binary }.toSet().size)
        assertEquals("npm install -g @zed-industries/codex-acp", HarnessPresetSpecs.first { it.id == "codex" }.installCommand)
    }

    test("a Risk tolerance picks its mode") {
        val all = modes("default", "acceptEdits", "plan", "bypassPermissions")
        assertEquals("default", riskOption(claude, all, Tolerance.Default))
        assertEquals("acceptEdits", riskOption(claude, all, Tolerance.Relaxed))
        assertEquals("bypassPermissions", riskOption(claude, all, Tolerance.Full))
        assertEquals("agent-full-access", riskOption(codex, modes("read-only", "workspace-write", "agent", "agent-full-access"), Tolerance.Full))
    }

    test("a missing mode falls back to a stricter one, never a looser one") {
        assertEquals("acceptEdits", riskOption(claude, modes("default", "acceptEdits"), Tolerance.Full))
        assertEquals("read-only", riskOption(codex, modes("read-only", "agent-full-access"), Tolerance.Relaxed))
        assertNull(riskOption(claude, modes("acceptEdits", "bypassPermissions"), Tolerance.Default))
    }

    test("strict, unknown harnesses and harnesses without modes ask") {
        assertNull(riskOption(claude, modes("default", "acceptEdits", "bypassPermissions"), Tolerance.Strict))
        assertNull(riskOption(HarnessConnection("x", "X", ExecutionConnection.Acp(listOf("other-acp"))), modes("default"), Tolerance.Full))
        assertNull(riskOption(claude, emptyList(), Tolerance.Full))
    }
}
