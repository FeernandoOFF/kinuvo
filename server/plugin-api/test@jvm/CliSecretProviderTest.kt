package kinuvo.server.plugin

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.secret.SecretEntry
import kinuvo.protocol.secret.SecretRefusal
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private class CliSecretProviderTestFixture {
    val dir = Files.createTempDirectory("cli-secret").toFile().also { it.deleteOnExit() }
    val cli = File(dir, "tool").apply {
        writeText("#!/bin/bash\nexit 0\n")
        setExecutable(true)
    }
    var wrote: String? = null
    val keychain = object : Keychain {
        override val name = "Fake"
        override suspend fun read() = wrote
        override suspend fun write(token: String) { wrote = token }
        override suspend fun delete() { wrote = null }
    }

    fun provider(probing: (() -> Unit)? = null, verification: () -> Unit = {}) = object : CliSecretProvider(dir, cli.path, keychain, { emptyMap() }) {
        override val scheme = "t"
        override val name = "Tool"
        override val tokenVariable = "TOOL_TOKEN"
        override val install = "install it"
        override val tokenHelp = "help"
        override val rejections = listOf("bad token")
        override suspend fun probe() = probing?.invoke().let { super.probe() }
        override suspend fun resolve(uri: String, reason: String) = ""
        override suspend fun verify(token: String) = verification()
        override fun found(entries: List<SecretEntry>) = ""
        override suspend fun browse(path: List<String>) = emptyList<SecretEntry>()
    }
}

val CliSecretProviderTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { CliSecretProviderTestFixture() } asContextForEach {
        test("a verification that times out or fails in any other way is a failed check, not a rejected token", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val failures = listOf<() -> Unit>(
                        { error("tool didn't finish within 60 seconds") },
                        { throw IllegalArgumentException("Invalid environment variable value: secret") },
                        { throw ProcessFailed("dial tcp: no such host") },
                    )
                    failures.forEach { failure ->
                        val refused = assertFailsWith<SecretProviderRefused> { provider(verification = failure).connect("tok") }
                        assertEquals(SecretRefusal.CheckFailed, refused.refusal)
                        assertNull(refused.cause)
                    }
                    assertNull(wrote)
                    assertEquals(SecretRefusal.TokenRejected, assertFailsWith<SecretProviderRefused> { provider { throw ProcessFailed("Error: Bad Token") }.connect("tok") }.refusal)
                }
            }
        }

        test("a --version probe that times out is a failed check, for connect and status", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val timeout = { error("tool didn't finish within 60 seconds") }
                    assertEquals(SecretRefusal.CheckFailed, assertFailsWith<SecretProviderRefused> { provider(timeout).connect("tok") }.refusal)
                    val status = provider(timeout).status()
                    assertEquals(SecretRefusal.CheckFailed.text, status.detail)
                    assertEquals(true, status.installed)
                    assertNull(wrote)
                }
            }
        }

        test("a CLI that is there but fails its --version probe is a failed check, only a missing one isn't installed", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    cli.writeText("#!/bin/bash\necho 'broken install' >&2\nexit 3\n")
                    assertEquals(SecretRefusal.CheckFailed, assertFailsWith<SecretProviderRefused> { provider().connect("tok") }.refusal)
                    provider().status().let {
                        assertEquals(SecretRefusal.CheckFailed.text, it.detail)
                        assertEquals(true, it.installed, "the token form stays available")
                    }
                    cli.delete()
                    assertEquals(SecretRefusal.CliMissing, assertFailsWith<SecretProviderRefused> { provider().connect("tok") }.refusal)
                    assertEquals(false, provider().status().installed)
                }
            }
        }

        test("a token with a NUL or newline is refused before the CLI runs", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var verified = false
                    listOf("a\u0000b", "a\nb", "a\rb", " ").forEach { token ->
                        assertEquals(SecretRefusal.InvalidToken, assertFailsWith<SecretProviderRefused> { provider { verified = true }.connect(token) }.refusal)
                    }
                    assertEquals(false, verified)
                    assertNull(wrote)
                }
            }
        }
    }
}
