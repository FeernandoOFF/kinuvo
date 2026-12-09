package kinuvo.protocol.mcp

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.agent.ConfigScope
import kotlin.test.*

val McpCatalogTest by testSuite {
    test("catalog has unique secure entries") {
        assertEquals(McpCatalog.size, McpCatalog.map { it.id }.toSet().size)
        McpCatalog.forEach { preset ->
            assertTrue(preset.url.startsWith("https://"), preset.id)
            if (preset.auth == McpPresetAuth.OwnClient) assertTrue(preset.scopes.isNotEmpty(), preset.id)
            assertEquals(preset.url, preset.server().url)
            assertEquals(ConfigScope.Agent, preset.server().scope)
        }
    }
}
