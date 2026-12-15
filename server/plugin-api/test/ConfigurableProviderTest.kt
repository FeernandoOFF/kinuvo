package kinuvo.server.plugin

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.settings.SecretUpdate
import kinuvo.protocol.settings.SettingsField
import kinuvo.protocol.settings.SettingsFieldType
import kinuvo.protocol.settings.SettingsSchema
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

val ConfigurableProviderTest by testSuite {
    val provider = object : ConfigurableProvider {
        override val id = "test.host"
        override val settings = SettingsSchema(listOf(
            SettingsField("url", "URL", SettingsFieldType.Url, defaultValue = "https://public.example"),
            SettingsField("key", "API key", sensitive = true),
            SettingsField("otherKey", "Other key", sensitive = true),
            SettingsField("limit", "Limit"),
        ))
        override val hostAccess = PluginAccess(network = setOf("url"), secrets = setOf("key", "otherKey"))
    }
    val saved = mapOf("url" to "https://private.example", "key" to "private-key", "otherKey" to "other-key")

    test("kept secrets require the same saved connection settings including defaults") {
        val keep = mapOf("key" to SecretUpdate.Keep)
        for (options in listOf(emptyMap(), mapOf("url" to "https://changed.example"), mapOf("url" to ""))) {
            assertEquals("Re-enter secrets when changing connection settings", assertFailsWith<IllegalArgumentException> {
                provider.merged(saved, options, keep)
            }.message)
        }
        assertEquals(mapOf("url" to "https://private.example", "limit" to "3", "key" to "private-key"),
            provider.merged(saved, mapOf("url" to "https://private.example", "limit" to "3"), keep))
        assertEquals(mapOf("key" to "private-key"), provider.merged(saved - "url", emptyMap(), keep))
        assertEquals(mapOf("url" to "https://public.example", "key" to "private-key"),
            provider.merged(saved - "url", mapOf("url" to "https://public.example"), keep))
    }

    test("changing hosts requires replacing or removing every kept secret") {
        val options = mapOf("url" to "https://changed.example")
        assertEquals(options + ("key" to "new-key"), provider.merged(saved, options, mapOf("key" to SecretUpdate.Replace("new-key"))))
        assertEquals(options, provider.merged(saved, options, mapOf("key" to SecretUpdate.Remove)))
        assertFailsWith<IllegalArgumentException> {
            provider.merged(saved, options, mapOf("key" to SecretUpdate.Replace("new-key"), "otherKey" to SecretUpdate.Keep))
        }
        assertEquals(options, provider.merged(emptyMap(), options, mapOf("key" to SecretUpdate.Keep)))
    }
}
