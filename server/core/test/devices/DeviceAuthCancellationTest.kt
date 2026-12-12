package kinuvo.server.devices

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.server.DeviceAuth
import kinuvo.server.inMemoryDatabase
import kinuvo.server.plugin.sha256
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant

private val time = Instant.parse("2026-10-10T00:00:00Z")

private fun hash(token: String) = sha256(token.encodeToByteArray()).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

/** Cancels each command right after it commits, the point where the snapshot refresh used to be skipped. */
val DeviceAuthCancellationTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("a revoke cancelled after it commits still revokes the credential in memory") {
        with(testScope) {
            inMemoryDatabase(Path("unused")).use { database ->
                val auth = DeviceAuth { time }.also { it.load(database) }
                val token = assertNotNull(auth.authenticate("phone", null, auth.currentPairingCode()))
                val other = assertNotNull(auth.authenticate("other", null, auth.currentPairingCode()))
                lateinit var job: Job
                auth.afterCommit = { job.cancel(); yield() }
                job = launch { auth.revoke(auth.paired(token).single { it.current }.id) }
                job.join()
                assertEquals(1, database.ownership.snapshot().devices.size)
                assertFalse(auth.valid(token))
                assertTrue(auth.valid(other))
            }
        }
    }

    test("a rotation cancelled after it commits no longer accepts the old token") {
        with(testScope) {
            inMemoryDatabase(Path("unused")).use { database ->
                val auth = DeviceAuth { time }.also { it.load(database) }
                val token = assertNotNull(auth.authenticate("phone", null, auth.currentPairingCode()))
                val other = assertNotNull(auth.authenticate("other", null, auth.currentPairingCode()))
                lateinit var job: Job
                auth.afterCommit = { job.cancel(); yield() }
                job = launch { auth.rotate(token) }
                job.join()
                assertNotNull(database.ownership.snapshot().tokens.single { it.tokenSha256 == hash(token) }.revokedAt)
                assertFalse(auth.valid(token))
                assertTrue(auth.valid(other))
            }
        }
    }

    test("a failed refresh fails closed") {
        with(testScope) {
            val database = inMemoryDatabase(Path("unused"))
            val auth = DeviceAuth { time }.also { it.load(database) }
            val token = assertNotNull(auth.authenticate("phone", null, auth.currentPairingCode()))
            assertTrue(auth.valid(token))
            auth.afterCommit = { error("refresh failed") }
            assertFailsWith<IllegalStateException> { auth.revoke(auth.paired(token).single().id) }
            assertFalse(auth.valid(token))
            database.close()
        }
    }
}
