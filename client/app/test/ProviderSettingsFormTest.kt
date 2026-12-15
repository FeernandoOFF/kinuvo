package kinuvo.app.agent

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.settings.*
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.service.*
import kinuvo.protocol.plugin.PluginAccess
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.settings.*
import kotlin.test.*

private class ProviderSettingsFormTestFixture {
    val schema = SettingsSchema(listOf(
        SettingsField("password", "Password", sensitive = true),
        SettingsField("url", "URL", defaultValue = "https://example.org"),
        SettingsField("topic", "Topic", sensitive = true, randomPrefix = "kinuvo-", link = SettingsFieldLink("url")),
    ))
    val setup = ServiceSetup(ServiceKind.Notifications,
        ServiceSettings("first", mapOf("password" to KnowledgeSettings.SECRET, "topic" to KnowledgeSettings.SECRET)),
        listOf(SettingsProvider("first", schema = schema), SettingsProvider("second", schema = schema)),
        setOf("password", "topic"))
}

val ProviderSettingsFormTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ProviderSettingsFormTestFixture() } asContextForEach {
        test("saved credentials are kept without becoming input values") {
            with(it) {
                val form = ProviderSettingsForm(setup)
                assertEquals("", form.value("password"))
                assertTrue(form.configured("password"))
                assertEquals(SecretUpdate.Keep, form.saveParams(ServiceKind.Notifications).secretUpdates["password"])
                assertFalse("password" in form.saveParams(ServiceKind.Notifications).settings.options)
                assertEquals(SecretUpdate.Replace("new"), form.change("password", "new").saveParams(ServiceKind.Notifications).secretUpdates["password"])
                assertEquals(SecretUpdate.Remove, form.removeSecret("password").testParams(ServiceKind.Notifications).secretUpdates["password"])
                assertEquals(SecretUpdate.Keep, form.removeSecret("password").keepSecret("password").saveParams(ServiceKind.Notifications).secretUpdates["password"])
            }
        }

        test("pending access names the host and secrets the picked provider still needs allowed") {
            with(it) {
                val instance = PluginInstanceId("test.plugin")
                val requested = PluginAccess(setOf("url"), secrets = setOf("password"))
                val waiting = setup.copy(access = mapOf("first" to ServiceAccess(instance, requested, PluginAccess(setOf("url"))), "second" to ServiceAccess(instance, requested, requested)))
                val access = assertNotNull(waiting.pendingAccess("first"))
                assertEquals(PluginAccess(secrets = setOf("password")), access.pending)
                assertNull(waiting.pendingAccess("second"))
                assertNull(waiting.pendingAccess(null))
                val form = ProviderSettingsForm(waiting)
                assertEquals(listOf("Connects to https://example.org" to "URL", "Reads Password" to "Secret"), form.accessRows(requested))
                assertEquals(listOf("Connects to https://self.example" to "URL"), form.change("url", "https://self.example").accessRows(PluginAccess(setOf("url"))))
            }
        }

        test("switching providers keeps independent drafts and defaults") {
            with(it) {
                val first = ProviderSettingsForm(setup).change("password", "first-secret").change("url", "https://first.example")
                val second = first.select("second")
                assertFalse(second.configured("password"))
                assertEquals("", second.value("password"))
                assertEquals("", second.value("url"))
                assertEquals("https://example.org", second.effectiveValue("url"))
                assertEquals("first-secret", second.change("password", "second-secret").select("first").value("password"))
                assertEquals(ServiceSettings(), second.select(null).saveParams(ServiceKind.Notifications).settings)
            }
        }

        test("selecting a configured installation loads its host and secret status before testing or saving") {
            with(it) {
                val saved = ServiceConfiguration(mapOf("url" to "https://private.example", "password" to KnowledgeSettings.SECRET), setOf("password"))
                val form = ProviderSettingsForm(setup.copy(configurations = mapOf("second" to saved))).select("second")
                assertEquals("https://private.example", form.value("url"))
                assertEquals("", form.value("password"))
                assertTrue(form.configured("password"))
                assertEquals("https://private.example", form.testParams(setup.kind).settings!!.options["url"])
                assertEquals(SecretUpdate.Keep, form.saveParams(setup.kind).secretUpdates["password"])
                val edited = form.change("url", "https://edited.example").select("first").select("second")
                assertEquals("https://edited.example", edited.value("url"))
            }
        }

        test("generic generators and links do not expose saved secrets or resolve references") {
            with(it) {
                val form = ProviderSettingsForm(setup)
                assertNull(form.link("topic"))
                val generated = form.generate("topic")
                assertTrue(generated.value("topic").startsWith("kinuvo-"))
                assertEquals("https://example.org/${generated.value("topic")}", generated.link("topic"))
                assertNull(generated.change("url", "javascript:alert(1)").link("topic"))
                assertNull(form.change("topic", "\${TOPIC}").link("topic"))
                assertEquals("https://example.org/a%2Fb", form.change("topic", "a/b").link("topic"))
            }
        }

        test("unsupported schemas and missing metadata cannot overwrite settings") {
            with(it) {
                val future = setup.copy(providers = listOf(SettingsProvider("first", schema = schema.copy(version = 2))))
                for (s in listOf(future, setup.copy(providers = emptyList()))) {
                    val form = ProviderSettingsForm(s)
                    assertFalse(form.editable)
                    assertFailsWith<IllegalStateException> { form.saveParams(ServiceKind.Notifications) }
                }
            }
        }

        test("unsupported field types only disable their own provider") {
            with(it) {
                for (version in listOf(1, 2)) {
                    val future = SettingsProvider("first", schema = SettingsSchema(listOf(SettingsField("timeout", "Timeout", SettingsFieldType("Duration"))), version))
                    val form = ProviderSettingsForm(setup.copy(providers = listOf(future, setup.providers.last())))
                    assertFalse(form.editable)
                    assertFailsWith<IllegalStateException> { form.saveParams(ServiceKind.Notifications) }
                    assertTrue(form.select("second").editable)
                }
            }
        }

        test("implicit defaults are displayed without being saved and explicit defaults are retained") {
            with(it) {
                val form = ProviderSettingsForm(setup)
                assertEquals("", form.value("url"))
                assertEquals("https://example.org", form.effectiveValue("url"))
                assertFalse("url" in form.saveParams(ServiceKind.Notifications).settings.options)
                assertFalse("url" in form.testParams(ServiceKind.Notifications).settings!!.options)
                val explicit = form.change("url", "https://example.org")
                assertEquals("https://example.org", explicit.saveParams(ServiceKind.Notifications).settings.options["url"])
                assertFalse("url" in explicit.change("url", "").saveParams(ServiceKind.Notifications).settings.options)
                val saved = ProviderSettingsForm(setup.copy(settings = setup.settings.copy(options = setup.settings.options + ("url" to "https://example.org"))))
                assertEquals("https://example.org", saved.saveParams(ServiceKind.Notifications).settings.options["url"])
            }
        }

        test("visible topics can be opened after reopening settings") {
            with(it) {
                val visibleSchema = schema.copy(fields = schema.fields.map { if (it.key == "topic") it.copy(sensitive = false) else it })
                val reopened = ProviderSettingsForm(setup.copy(settings = setup.settings.copy(options = setup.settings.options + ("topic" to "kinuvo-saved")),
                    providers = listOf(SettingsProvider("first", schema = visibleSchema))))
                assertEquals("kinuvo-saved", reopened.value("topic"))
                assertEquals("https://example.org/kinuvo-saved", reopened.link("topic"))
                val generated = reopened.generate("topic")
                assertEquals(generated.value("topic"), generated.saveParams(ServiceKind.Notifications).settings.options["topic"])
                assertFalse("topic" in generated.saveParams(ServiceKind.Notifications).secretUpdates)
            }
        }
    }
}
