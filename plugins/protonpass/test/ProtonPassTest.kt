package kinuvo.plugins.protonpass

import kinuvo.plugins.protonpass.ProtonPassTestFixture.Companion.TOKEN_VAR

import kinuvo.plugins.protonpass.ProtonPassTestFixture.FakeKeychain

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.plugin.Keychain
import kinuvo.protocol.secret.SecretEntry
import kinuvo.protocol.secret.SecretRefusal
import kinuvo.server.plugin.SecretProviderRefused
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class ProtonPassTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val dir = temporaryDirectories.create("protonpass").toFile()
    val session = File(dir, "session")
    val reasons = File(dir, "reasons")
    val keychain = FakeKeychain()

    /** A stand-in for pass-cli: token `good` signs in; items need a session and a reason. */
    val cli = File(dir, "pass-cli").apply {
        writeText(
            """
            #!/bin/bash
            S="${'$'}PROTON_PASS_SESSION_DIR/session"
            need() { [ -f "${'$'}S" ] || { echo "Error: Unauthorized" >&2; exit 1; }; }
            case "${'$'}1 ${'$'}2" in
              "--version "*) echo "Proton Pass CLI 2.3.3" ;;
              "login "*) [ "${'$'}PROTON_PASS_PERSONAL_ACCESS_TOKEN" = denied ] && { echo "Error: Unauthorized" >&2; exit 1; }; [ "${'$'}PROTON_PASS_PERSONAL_ACCESS_TOKEN" = offline ] && { echo "Error: connection refused (token ${'$'}PROTON_PASS_PERSONAL_ACCESS_TOKEN)" >&2; exit 1; }; [ "${'$'}PROTON_PASS_PERSONAL_ACCESS_TOKEN" = good ] || { echo "Error: Invalid token" >&2; exit 1; }; mkdir -p "${'$'}PROTON_PASS_SESSION_DIR"; touch "${'$'}S" ;;
              "logout "*) rm -f "${'$'}S" ;;
              "info "*) need; echo "- Agent: kinuvo" ;;
              "vault list") need; echo '{"vaults":[{"name":"Kinuvo","vault_id":"v","share_id":"s"}]}' ;;
              "item list") need; echo '{"items":[{"id":"i","title":"GitHub","item_type":"login"},{"id":"j","title":"anytype","item_type":"custom"}]}' ;;
              "item view")
                need
                [ -n "${'$'}PROTON_PASS_AGENT_REASON" ] || { echo "Error: reason required" >&2; exit 1; }
                echo "${'$'}PROTON_PASS_AGENT_REASON" >> "${'$'}PROTON_PASS_SESSION_DIR/../reasons"
                case "${'$'}3" in
                  pass://Kinuvo/GitHub/password) echo "hunter2" ;;
                  --vault-name) [ "${'$'}6" = GitHub ] && echo '{"item":{"content":{"title":"GitHub","note":"","content":{"Login":{"email":"me@x.com","username":"","password":"hunter2","urls":["https://github.com"],"totp_uri":"otpauth://x","passkeys":[]}},"extra_fields":[{"name":"api_key","type":"hidden"}]}}}' \
                    || echo '{"item":{"content":{"title":"anytype","note":"n","content":{"Custom":{"sections":[{"section_name":"","section_fields":[{"name":"key","content":{"Hidden":"s1"}}]},{"section_name":"Prod","section_fields":[{"name":"key","content":{"Hidden":"s2"}}]}]}},"extra_fields":[]}}}' ;;
                  *) echo "Error: Field does not exist: x" >&2; exit 1 ;;
                esac ;;
              *) echo "Error: unknown" >&2; exit 2 ;;
            esac
            """.trimIndent() + "\n"
        )
        setExecutable(true)
    }

    fun pass(env: Map<String, String> = emptyMap(), keychain: Keychain? = this.keychain, cli: String = this.cli.path) =
        ProtonPass(dir, { env }, keychain, cli)

    companion object {
        const val TOKEN_VAR = "PROTON_PASS_PERSONAL_ACCESS_TOKEN"
    }

    class FakeKeychain : Keychain {
        var token: String? = null
        override val name = "Fake Keychain"
        override suspend fun read() = token
        override suspend fun write(token: String) { this.token = token }
        override suspend fun delete() { token = null }
    }
}

val ProtonPassTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ProtonPassTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("signs in when needed and sends the reason", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    keychain.token = "good"
                    val pass = pass()
                    assertEquals("hunter2", pass.resolve("pass://Kinuvo/GitHub/password", "Kinuvo: MCP server github (Agent default)"))
                    File(dir, "protonpass/session").delete()
                    assertEquals("hunter2", pass.resolve("pass://Kinuvo/GitHub/password", "again"))
                    assertEquals(listOf("Kinuvo: MCP server github (Agent default)", "again"), reasons.readLines())
                    val missing = assertFailsWith<IllegalStateException> { pass.resolve("pass://Kinuvo/GitHub/nope", "r") }
                    assertEquals("Field does not exist: x", missing.message)
                }
            }
        }

        test("connect keeps only a token that signs in", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val pass = pass()
                    assertEquals(SecretRefusal.TokenRejected.text, assertFailsWith<IllegalStateException> { pass.connect("bad") }.message)
                    assertNull(keychain.token)
                    pass.connect(" good ")
                    assertEquals("good", keychain.token)
                    keychain.token = null
                    pass.connect("# How to use pass-cli\n```\n$TOKEN_VAR=\"good\" pass-cli login\n```")
                    assertEquals("good", keychain.token)
                    assertTrue(pass.status().let { it.connected && "1 vaults" in it.detail })
                    pass.disconnect()
                    assertNull(keychain.token)
                    assertFalse(pass.status().connected)
                }
            }
        }

        test("only a confirmed refusal blames the token, and no failure echoes CLI output", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val pass = pass()
                    val offline = assertFailsWith<SecretProviderRefused> { pass.connect("offline") }
                    assertEquals(SecretRefusal.CheckFailed, offline.refusal)
                    assertEquals(SecretRefusal.CheckFailed.text, offline.message)
                    assertNull(offline.cause)
                    assertNull(keychain.token)
                    assertEquals(SecretRefusal.CheckFailed, assertFailsWith<SecretProviderRefused> { pass.connect("denied") }.refusal)
                    keychain.token = "offline"
                    assertEquals(SecretRefusal.CheckFailed.text, pass.status().detail)
                }
            }
        }

        test("falls back to the environment without a keychain", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val pass = pass(env = mapOf("PROTON_PASS_PERSONAL_ACCESS_TOKEN" to "good"), keychain = null)
                    assertEquals("hunter2", pass.resolve("pass://Kinuvo/GitHub/password", "r"))
                    assertTrue("ROTON_PASS_PERSONAL_ACCESS_TOKEN" in pass.status().tokenStorage)
                    assertTrue(File(dir, ".env").path in pass.status().tokenStorage)
                    assertEquals(SecretRefusal.NoKeychain, assertFailsWith<SecretProviderRefused> { pass.connect("good") }.refusal)
                    assertEquals(SecretRefusal.HeldInEnv, assertFailsWith<SecretProviderRefused> { pass.disconnect() }.refusal)
                }
            }
        }

        test("browses names not values", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    keychain.token = "good"
                    val pass = pass()
                    assertEquals(listOf(SecretEntry("Kinuvo")), pass.browse(emptyList()))
                    assertEquals(listOf(SecretEntry("anytype", "custom"), SecretEntry("GitHub", "login")), pass.browse(listOf("Kinuvo")))
                    val fields = pass.browse(listOf("Kinuvo", "GitHub"))
                    assertEquals(listOf("email", "password", "url", "totp", "api_key"), fields.map { it.name })
                    assertFalse(fields.toString().contains("hunter2"))
                    assertEquals(listOf("key", "Prod.key", "note"), pass.browse(listOf("Kinuvo", "anytype")).map { it.name })
                }
            }
        }

        test("reports a missing cli", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val status = pass(cli = File(dir, "absent").path).status()
                    assertFalse(status.installed)
                    assertTrue("brew install protonpass/tap/pass-cli" in status.detail)
                }
            }
        }
    }
}
