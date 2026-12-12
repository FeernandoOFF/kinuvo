package kinuvo.server

import kinuvo.server.SecretsTestFixture.FakeProvider

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.toolSpec
import kinuvo.server.plugin.SecretProvider
import kinuvo.server.plugin.SecretReferences
import kinuvo.protocol.secret.SecretEntry
import kinuvo.protocol.secret.SecretProviderStatus
import kinuvo.protocol.secret.SecretRefusal
import kinuvo.protocol.session.ToolCallId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource

private class SecretsTestFixture {
    class FakeProvider : SecretProvider {
        override val scheme = "pass"
        override val name = "Fake"
        val reads = mutableListOf<Pair<String, String>>()
        var values = mapOf("pass://Kinuvo/GitHub/token" to "ghp_1")
        override suspend fun resolve(uri: String, reason: String): String {
            reads += uri to reason
            return values[uri] ?: error("Field does not exist")
        }
        override suspend fun status() = SecretProviderStatus(scheme, name)
        override suspend fun connect(token: String) {}
        override suspend fun disconnect() {}
        override suspend fun browse(path: List<String>) = emptyList<SecretEntry>()
    }

    val provider = FakeProvider()
    val time = TestTimeSource()
    val secrets = Secrets(listOf(provider), ttl = 5.minutes, time = time)
}

val SecretsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SecretsTestFixture() } asContextForEach {
        test("expands variables and references in one pass", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val value = secrets.expand("Bearer \${pass://Kinuvo/GitHub/token} for \${USER} \${HOME:-/home}", mapOf("USER" to "\${OTHER}"), "Kinuvo: test")
                    assertEquals("Bearer ghp_1 for \${OTHER} /home", value)
                    assertEquals(listOf("pass://Kinuvo/GitHub/token" to "Kinuvo: test"), provider.reads)
                }
            }
        }

        test("variables can hold references", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val env = mapOf("GITHUB_TOKEN" to "\${pass://Kinuvo/GitHub/token}")
                    assertEquals("token ghp_1", secrets.expand("token \${GITHUB_TOKEN}", env, "Kinuvo: test"))
                }
            }
        }

        test("caches until ttl or refresh", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    repeat(2) { secrets.resolve("pass://Kinuvo/GitHub/token", "r") }
                    assertEquals(1, provider.reads.size)
                    time += 6.minutes
                    provider.values = mapOf("pass://Kinuvo/GitHub/token" to "ghp_2")
                    assertEquals("ghp_2", secrets.resolve("pass://Kinuvo/GitHub/token", "r"))
                    provider.values = mapOf("pass://Kinuvo/GitHub/token" to "ghp_3")
                    secrets.refresh()
                    assertEquals("ghp_3", secrets.resolve("pass://Kinuvo/GitHub/token", "r"))
                }
            }
        }

        test("refresh wins over a read in flight", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    lateinit var secrets: Secrets
                    var reads = 0
                    val racing = object : SecretProvider by provider {
                        override suspend fun resolve(uri: String, reason: String) = "stale".also { reads++; secrets.refresh() }
                    }
                    secrets = Secrets(listOf(racing), time = time)
                    repeat(2) { secrets.resolve("pass://Kinuvo/GitHub/token", "r") }
                    assertEquals(2, reads)
                }
            }
        }

        test("redacts secrets in memory", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    secrets.resolve("pass://Kinuvo/GitHub/token", "r")
                    assertEquals("token=•••• ok", secrets.redact("token=ghp_1 ok"))
                    val echo = object : kinuvo.server.plugin.Tool {
                        override val descriptor = kinuvo.server.plugin.toolSpec("echo", "")
                        override suspend fun execute(args: kotlinx.serialization.json.JsonObject): String = error("bad ghp_1")
                    }
                    assertEquals("bad ••••", assertFailsWith<IllegalStateException> { secrets.redacting(echo).execute(kotlinx.serialization.json.JsonObject(emptyMap())) }.message)
                    time += 6.minutes
                    assertEquals("token=ghp_1", secrets.redact("token=ghp_1"))
                }
            }
        }

        test("redacts app results and their failures", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    provider.values = mapOf("pass://Kinuvo/GitHub/token" to "gh\"p_2")
                    secrets.resolve("pass://Kinuvo/GitHub/token", "r")
                    var fail = false
                    val app = object : kinuvo.server.plugin.Tool {
                        override val descriptor = kinuvo.server.plugin.toolSpec("app", "")
                        override suspend fun execute(args: kotlinx.serialization.json.JsonObject) = ""
                        override suspend fun executeResult(args: kotlinx.serialization.json.JsonObject, callId: String, run: kinuvo.server.plugin.ToolRun) =
                            if (fail) error("bad gh\"p_2") else kinuvo.protocol.session.SessionEntry.ToolResult(ToolCallId(callId), "app", "gh\"p_2",
                                appResult = kotlinx.serialization.json.buildJsonObject { put("text", kotlinx.serialization.json.JsonPrimitive("key gh\"p_2")) })
                    }
                    val run = object : kinuvo.server.plugin.ToolRun {
                        override val tools = emptyList<kinuvo.harness.ToolSpec>()
                        override suspend fun call(name: String, args: String) = error("unused")
                    }
                    val result = secrets.redacting(app).executeResult(kotlinx.serialization.json.JsonObject(emptyMap()), "call", run)
                    assertEquals("••••", result.output)
                    assertEquals("\"key ••••\"", result.appResult!!["text"].toString())
                    fail = true
                    assertEquals("bad ••••", assertFailsWith<IllegalStateException> { secrets.redacting(app).executeResult(kotlinx.serialization.json.JsonObject(emptyMap()), "call", run) }.message)
                }
            }
        }

        test("errors name the reference", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val missing = assertFailsWith<IllegalStateException> { secrets.expand("\${pass://Kinuvo/None/token}", emptyMap(), "r") }
                    assertEquals("Can't read pass://Kinuvo/None/token: the Fake provider failed (IllegalStateException)", missing.message)
                    assertFailsWith<IllegalStateException> { secrets.expand("\${op://Vault/Item/field}", emptyMap(), "r") }
                    assertFailsWith<IllegalStateException> { secrets.expand("\${UNSET}", emptyMap(), "r") }
                }
            }
        }

        test("a failed read never carries the provider's message or cause, even through the legacy provider route", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val leaky = object : SecretProvider by provider {
                        override suspend fun resolve(uri: String, reason: String): String =
                            throw leakyFailure()
                    }
                    val secrets = Secrets(listOf(leaky))
                    val reference = "\${pass://Kinuvo/GitHub/token}"
                    val failure = assertFailsWith<IllegalStateException> { secrets.resolve("pass://Kinuvo/GitHub/token", "r") }
                    failure.assertNoSentinel()
                    val argument = Secrets(listOf(object : SecretProvider by provider {
                        override suspend fun resolve(uri: String, reason: String): String = throw leakyFailure(argument = true)
                    }))
                    assertFailsWith<IllegalStateException> { argument.resolve("pass://Kinuvo/GitHub/token", "r") }.assertNoSentinel()
                    val keys = object : kinuvo.server.plugin.Keychain {
                        override val name = "Memory"
                        override suspend fun read(): String? = null
                        override suspend fun write(token: String) {}
                        override suspend fun delete() {}
                    }
                    val key = kinuvo.server.plugin.StoredProviderKey("p", "Provider", "P_KEY", secrets, keys, keys, { emptyMap() })
                    val saved = assertFailsWith<IllegalStateException> { key.save(reference) }
                    saved.assertNoSentinel()
                    assertFalse(SENTINEL in saved.toWireError().message)
                    val refused = Secrets(listOf(object : SecretProvider by provider {
                        override suspend fun resolve(uri: String, reason: String): String =
                            throw kinuvo.server.plugin.SecretProviderRefused(SecretRefusal.NotConnected)
                    }))
                    assertEquals("Can't read pass://Kinuvo/GitHub/token: ${SecretRefusal.NotConnected.text}",
                        assertFailsWith<IllegalStateException> { refused.resolve("pass://Kinuvo/GitHub/token", "r") }.message)
                }
            }
        }

        test("recognizes single references") {
            with(it) {
                assertTrue(SecretReferences.isReference("\${pass://Kinuvo/Anytype/api key}"))
                assertFalse(SecretReferences.isReference("Bearer \${pass://Kinuvo/GitHub/token}"))
                assertFalse(SecretReferences.isReference("plain-key"))
                assertTrue(SecretReferences.hasSecret("--token=\${pass://Kinuvo/GitHub/token}"))
                assertFalse(SecretReferences.hasSecret("--token=\${TOKEN}"))
                val reference = kinuvo.protocol.secret.secretReference("pass", listOf("My Vault", "GitHub/API", "Prod.key}"))
                assertEquals("\${pass://My Vault/GitHub%2FAPI/Prod.key%7D}", reference)
                assertTrue(SecretReferences.isReference(reference))
            }
        }
    }
}
