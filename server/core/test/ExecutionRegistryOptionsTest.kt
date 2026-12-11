package kinuvo.server.execution

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.execution.*
import kotlin.test.*

val ExecutionRegistryOptionsTest by testSuite {
    test("negotiation keeps known options and their defaults") {
        val registry = ExecutionRegistry()
        registry.save(HarnessConnection("codex", "Codex", ExecutionConnection.Acp(listOf("codex-acp"))))
        val mode = HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, listOf(HarnessOptionValue("read-only", "Read-only"), HarnessOptionValue("agent", "Auto")), current = "agent")
        suspend fun options() = registry.catalog().connections.single().capabilities.options
        registry.negotiated("codex", ExecutionCapabilities(options = listOf(mode)))
        registry.negotiated("codex", ExecutionCapabilities())
        assertEquals(listOf(mode), options())
        registry.negotiated("codex", ExecutionCapabilities(options = listOf(mode.copy(current = null))))
        assertEquals("agent", options().single().current)
    }
}
