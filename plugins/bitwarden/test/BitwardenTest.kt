package kinuvo.plugins.bitwarden

import kinuvo.plugins.bitwarden.BitwardenTestFixture.FakeKeychain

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

private class BitwardenTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val dir = temporaryDirectories.create("bitwarden").toFile()
    val keychain = FakeKeychain()

    /** A stand-in for bws: token `good` signs in; the server URL is echoed into the log. */
    val cli = File(dir, "bws").apply {
        writeText(
            """
            #!/bin/bash
            echo "${'$'}BWS_SERVER_URL ${'$'}@" >> "${File(dir, "args").path}"
            [ "${'$'}1" = --version ] && { echo "bws 1.0.0"; exit 0; }
            [ "${'$'}BWS_ACCESS_TOKEN" = offline ] && { echo "Error: error sending request: dns error (token ${'$'}BWS_ACCESS_TOKEN)" >&2; exit 1; }
            [ "${'$'}BWS_ACCESS_TOKEN" = denied ] && { echo "Error: Unauthorized" >&2; exit 1; }
            [ "${'$'}BWS_ACCESS_TOKEN" = wrongversion ] && { printf 'Error: \n   0: Is the wrong version\n\nLocation:\n   crates/bws/src/main.rs:67\n' >&2; exit 1; }
            [ "${'$'}BWS_ACCESS_TOKEN" = good ] || { echo "Error: Access token is not valid" >&2; exit 1; }
            case "${'$'}1 ${'$'}2" in
              "project list") echo '[{"id":"p1","name":"Kinuvo"},{"id":"p2","name":"Other"}]' ;;
              "secret list")
                [ "${'$'}3" = p1 ] && echo '[{"id":"s1","projectId":"p1","key":"GITHUB_TOKEN","value":"ghp_1"},{"id":"s2","projectId":"p1","key":"ANYTYPE","value":"any"}]' || echo '[]' ;;
              "secret get") [ "${'$'}3" = s1 ] && echo '{"id":"s1","key":"GITHUB_TOKEN","value":"ghp_1"}' || { echo "Error: not found" >&2; exit 1; } ;;
              *) echo "Error: unknown" >&2; exit 2 ;;
            esac
            """.trimIndent() + "\n"
        )
        setExecutable(true)
    }

    fun bws(env: Map<String, String> = emptyMap(), keychain: Keychain? = this.keychain, cli: String = this.cli.path) =
        Bitwarden(dir, { env }, keychain, cli)

    class FakeKeychain : Keychain {
        var token: String? = null
        override val name = "Fake Keychain"
        override suspend fun read() = token
        override suspend fun write(token: String) { this.token = token }
        override suspend fun delete() { token = null }
    }
}

val BitwardenTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { BitwardenTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("reads by project and key or by id", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    keychain.token = "good"
                    val bws = bws(mapOf("BWS_SERVER_URL" to "https://vault.bitwarden.eu"))
                    assertEquals("ghp_1", bws.resolve("bws://Kinuvo/GITHUB_TOKEN", "r"))
                    assertEquals("ghp_1", bws.resolve("bws://s1", "r"))
                    assertEquals("No secret NOPE in Kinuvo", assertFailsWith<IllegalStateException> { bws.resolve("bws://Kinuvo/NOPE", "r") }.message)
                    assertEquals("No project Missing shared with Kinuvo", assertFailsWith<IllegalStateException> { bws.resolve("bws://Missing/X", "r") }.message)
                    val args = File(dir, "args").readText()
                    assertFalse("good" in args)
                    assertTrue(args.lines().filter { it.isNotBlank() }.all { it.startsWith("https://vault.bitwarden.eu ") })
                }
            }
        }

        test("connect keeps only a token that signs in", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val bws = bws()
                    assertEquals(SecretRefusal.TokenRejected.text, assertFailsWith<IllegalStateException> { bws.connect("bad") }.message)
                    assertNull(keychain.token)
                    bws.connect(" good ")
                    assertEquals("good", keychain.token)
                    assertTrue(bws.status().let { it.connected && "2 projects" in it.detail && it.levels == 2 })
                    bws.disconnect()
                    assertFalse(bws.status().connected)
                }
            }
        }

        test("browses keys not values", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    keychain.token = "good"
                    val bws = bws()
                    assertEquals(listOf(SecretEntry("Kinuvo"), SecretEntry("Other")), bws.browse(emptyList()))
                    val keys = bws.browse(listOf("Kinuvo"))
                    assertEquals(listOf("ANYTYPE", "GITHUB_TOKEN"), keys.map { it.name })
                    assertFalse(keys.toString().contains("ghp_1"))
                }
            }
        }

        test("only a confirmed refusal blames the token, and no failure echoes CLI output", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val bws = bws()
                    val offline = assertFailsWith<SecretProviderRefused> { bws.connect("offline") }
                    assertEquals(SecretRefusal.CheckFailed, offline.refusal)
                    assertEquals(SecretRefusal.CheckFailed.text, offline.message)
                    assertNull(offline.cause)
                    assertNull(keychain.token)
                    assertEquals(SecretRefusal.CheckFailed, assertFailsWith<SecretProviderRefused> { bws.connect("denied") }.refusal)
                    assertEquals(SecretRefusal.TokenRejected, assertFailsWith<SecretProviderRefused> { bws.connect("wrongversion") }.refusal)
                    keychain.token = "offline"
                    assertEquals(SecretRefusal.CheckFailed.text, bws.status().detail)
                    keychain.token = "bad"
                    assertEquals(SecretRefusal.CheckFailed.text, bws.status().detail)
                }
            }
        }

        test("falls back to the environment without a keychain", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val bws = bws(env = mapOf("BWS_ACCESS_TOKEN" to "good"), keychain = null)
                    assertEquals("ghp_1", bws.resolve("bws://Kinuvo/GITHUB_TOKEN", "r"))
                    assertEquals(SecretRefusal.NoKeychain, assertFailsWith<SecretProviderRefused> { bws.connect("good") }.refusal)
                }
            }
        }

        test("reports a missing cli", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    assertFalse(bws(cli = File(dir, "absent").path).status().installed)
                }
            }
        }
    }
}
