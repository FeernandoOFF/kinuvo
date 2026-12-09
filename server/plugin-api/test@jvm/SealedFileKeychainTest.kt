package kinuvo.server.plugin

import kinuvo.server.plugin.SealedFileKeychainTestFixture.AesSealer.Companion.newKey

import kinuvo.server.plugin.SealedFileKeychainTestFixture.AesSealer

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

private class SealedFileKeychainTestFixture {
    val dir = Files.createTempDirectory("sealed").toFile().also { it.deleteOnExit() }
    val file = File(dir, "token.enc")

    class AesSealer(var key: SecretKeySpec = newKey()) : Sealer {
        override fun seal(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also(SecureRandom()::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
            return iv + cipher.doFinal(plain)
        }

        override fun open(sealed: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12)) }
            return cipher.doFinal(sealed, 12, sealed.size - 12)
        }

        companion object {
            fun newKey() = SecretKeySpec(ByteArray(32).also(SecureRandom()::nextBytes), "AES")
        }
    }

    fun keychain(sealer: Sealer) = SealedFileKeychain(Path(file.path), sealer, "Test")
}

val SealedFileKeychainTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SealedFileKeychainTestFixture() } asContextForEach {
        test("round trips through a fresh instance without plaintext on disk") {
            with(it) {
                val sealer = AesSealer()
                keychain(sealer).write("secret-token")
                assertEquals("secret-token", keychain(sealer).read())
                assertFalse("secret-token" in file.readText())
            }
        }

        test("uses a new iv for every write") {
            with(it) {
                val chain = keychain(AesSealer())
                chain.write("same")
                val first = file.readText()
                chain.write("same")
                assertFalse(first == file.readText())
            }
        }

        test("an unreadable entry reads as absent and the next write replaces it") {
            with(it) {
                val sealer = AesSealer()
                keychain(sealer).write("old")
                sealer.key = AesSealer.newKey()
                assertNull(keychain(sealer).read())
                file.writeText("not base64 !!")
                assertNull(keychain(sealer).read())
                keychain(sealer).write("new")
                assertEquals("new", keychain(sealer).read())
            }
        }

        test("delete removes the entry") {
            with(it) {
                val chain = keychain(AesSealer())
                chain.write("x")
                chain.delete()
                assertNull(chain.read())
            }
        }
    }
}
