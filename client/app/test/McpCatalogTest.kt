package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.settings.*
import kotlin.test.*

val McpCatalogTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("presets round trip through their item") {
        McpCatalog.forEach { assertEquals(it, presetOf(presetItem(it))) }
        assertNull(presetOf("Agent/notion"))
        assertNull(presetOf(null))
    }

    test("presets prefill what their sign in needs") {
        val names = Regex("[A-Za-z0-9._-]{1,64}")
        assertTrue(McpCatalog.all { names.matches(it.id) && it.url.startsWith("https://") })
        assertEquals(McpCatalog.size, McpCatalog.map { it.id }.distinct().size)
        assertEquals("Bearer ", McpCatalog.first { it.auth == McpPresetAuth.Token }.server().headers["Authorization"])
        val google = McpCatalog.first { it.auth == McpPresetAuth.OwnClient }.server()
        assertTrue(google.oauth!!.scopes.isNotEmpty())
        assertNull(McpCatalog.first { it.auth == McpPresetAuth.OAuth }.server().oauth)
    }
}
