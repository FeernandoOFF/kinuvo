package kinuvo.plugins.exec

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private class SshBackendTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val control = temporaryDirectories.create("ssh").toFile()

    /** KINUVO_SSH_TARGET=user@host KINUVO_SSH_DIR=/abs/remote/dir to run against a real machine. */
}

val SshBackendTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SshBackendTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("builds ssh invocation with shared connection") {
            with(it) {
                val b = SshBackend("box", "me", 2222, null, listOf("/srv/app"), mapOf("A" to "it's"), control, Sources.system().dispatchers.io)
                val argv = b.argv(b.remoteCommand("echo hi", "/srv/app"))
                assertEquals(listOf("ssh", "-o", "BatchMode=yes", "-o", "ControlMaster=auto", "-o", "ControlPersist=10m", "-o", "ControlPath=${File(control, "%C").path}", "-p", "2222", "me@box"), argv.dropLast(1))
                val check = SshBackend("box", null, null, null, listOf("/srv"), emptyMap(), null, Sources.system().dispatchers.io).argv("true")
                assertEquals(listOf("ssh", "-o", "BatchMode=yes", "-o", "ControlMaster=no", "-o", "ControlPath=none", "box", "true"), check)
                assertTrue(argv.last().startsWith("cd '/srv/app' && bash -c ") && argv.last().endsWith(" 'echo hi'"))
                assertTrue("it's" !in argv.joinToString(" "))
            }
        }

        test("exports arrive on stdin ahead of the scripts input") {
            with(it) {
                val b = SshBackend("box", null, null, null, listOf("/tmp"), mapOf("A" to "it's \"q\"\nline"), control, Sources.system().dispatchers.io)
                val p = ProcessBuilder("sh", "-c", b.remoteCommand("printf '%s|' \"\$A\"; cat", "/tmp")).start()
                p.outputStream.use { it.write(b.input("piped")!!.toByteArray()) }
                assertEquals("it's \"q\"\nline|piped", p.inputStream.bufferedReader().readText())
            }
        }
    }
}
