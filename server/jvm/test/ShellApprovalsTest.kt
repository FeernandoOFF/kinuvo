package kinuvo.plugins.exec

import kinuvo.testing.fixedSources
import kinuvo.sources.Sources
import kinuvo.sources.system
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.ApprovalPolicy
import kinuvo.server.Verdict
import kinuvo.server.store.AgentFiles
import kinuvo.server.store.FileTrustRules
import kinuvo.server.store.FileStore
import kinuvo.server.store.RoomSessions
import kinuvo.testing.server.inMemoryDatabase
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import java.io.File
import kinuvo.server.plugin.ownedBy
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class ShellApprovalsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val ShellApprovalsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ShellApprovalsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("always allow saves command keys") {
            with(it) {
                val files = AgentFiles(Path(temporaryDirectories.create("harness-test").toFile().path))
                val store = FileStore(files, RoomSessions(inMemoryDatabase(files.home), fixedSources()))
                val base = store.agents().single()
                val policy = ApprovalPolicy(base, FileTrustRules(files))
                val shell = kinuvo.server.plugin.PluginTools(listOf(ShellTool(HostBackend(listOf(File(files.agent(base.id).toString())), Sources.system().dispatchers.io))))
                    .ownedBy(kinuvo.protocol.plugin.PluginInstanceId("kinuvo.exec")).tools.single()
                val args = """{"command":"./gradlew test --tests core"}"""

                assertEquals(Verdict.Run, policy.decide(shell, """{"command":"git status && ls"}"""))
                val ask = assertIs<Verdict.Ask>(policy.decide(shell, args))
                assertEquals(listOf("./gradlew test"), ask.trustKeys)
                policy.trust(shell, ask.trustKeys)
                assertEquals(Verdict.Run, policy.decide(shell, """{"command":"./gradlew test --tests desktop && git log"}"""))
                assertIs<Verdict.Ask>(policy.decide(shell, """{"command":"./gradlew run"}"""))
                assertEquals(listOf("./gradlew test"), policy.rules().shell)
                assertIs<Verdict.Block>(policy.decide(shell, """{"command":"rm -rf ~"}"""))
                for (command in listOf("git status", "ls", "true")) {
                    FileTrustRules(files).update(base.id) { it.copy(shell = it.shell + command) }
                }
                for (command in listOf("git -C . -ccore.fsmonitor=./hook status", "/usr/bin/time -f payload -o report true", "timeout 5 time --output=report ls")) {
                    val json = kotlinx.serialization.json.buildJsonObject { put("command", kotlinx.serialization.json.JsonPrimitive(command)) }
                    assertTrue(assertIs<Verdict.Ask>(policy.decide(shell, json.toString())).trustKeys.isEmpty())
                }
            }
        }
    }
}
