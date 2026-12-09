package kinuvo.plugins.mcp

import kinuvo.plugins.mcp.KeychainSignInsTestFixture.FakeKeychain

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.Keychain
import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class KeychainSignInsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val dir = temporaryDirectories.create("mcp-auth").toFile()
    val sandbox = SandboxSignIns(Path(dir.toString()))
    val keychain = FakeKeychain()
    val signIn = McpSignIn("https://mcp.example/mcp", "https://auth.example/token", "client", accessToken = "access", refreshToken = "refresh")

    class FakeKeychain : Keychain {
        var value: String? = null
        override val name = "Fake Keychain"
        override suspend fun read() = value
        override suspend fun write(token: String) { value = token }
        override suspend fun delete() { value = null }
    }
}

val KeychainSignInsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { KeychainSignInsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("a fresh store reads what the keychain holds") {
            with(it) {
                KeychainSignIns(keychain, sandbox).put("shared/linear", signIn)
                assertEquals(signIn, KeychainSignIns(keychain, sandbox).get("shared/linear"))
                assertTrue(dir.walkTopDown().none { it.isFile }, "no sign-in file is written")
                assertTrue("access" in keychain.value.orEmpty())
            }
        }

        test("removes one sign in or every one under a prefix") {
            with(it) {
                val store = KeychainSignIns(keychain, sandbox)
                store.put("shared/a", signIn)
                store.put("agents/x/b", signIn)
                store.put("agents/x/c", signIn)
                store.put("agents/xy/d", signIn)
                store.remove("shared/a")
                store.removeAll("agents/x")
                assertNull(store.get("shared/a"))
                assertNull(store.get("agents/x/b"))
                assertNull(store.get("agents/x/c"))
                assertEquals(signIn, store.get("agents/xy/d"))
                store.removeAll("agents/xy")
                assertNull(keychain.value)
            }
        }

        test("moves a sandbox sign in into the keychain") {
            with(it) {
                sandbox.put("shared/linear", signIn)
                assertEquals(signIn, KeychainSignIns(keychain, sandbox).get("shared/linear"))
                assertNull(sandbox.get("shared/linear"))
                assertFalse(dir.walkTopDown().any { it.isFile })
                assertEquals(signIn, KeychainSignIns(keychain, sandbox).get("shared/linear"))
            }
        }
    }
}
