package kinuvo.plugins.exec

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.server.Policy
import kinuvo.server.Tolerance
import kinuvo.server.Verdict
import kinuvo.server.plugin.PluginTools
import kinuvo.server.plugin.ownedBy
import kinuvo.server.store.AgentFiles
import kinuvo.server.store.FileStore
import kinuvo.server.store.FileTrustRules
import kinuvo.server.store.RoomSessions
import kinuvo.sources.Sources
import kinuvo.sources.system
import kinuvo.testing.fixedSources
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.server.inMemoryDatabase
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs

private val UNCHECKABLE = listOf(
    "cmd.exe /c \"git push origin main\"", "CMD.EXE /c \"git push origin main\"", "PowerShell.exe -Command git push origin main",
    "powershell -Command git push origin main", "PWSH -c 'git push origin main'", "python3.12 -c 'import os; os.system(\"git push origin main\")'",
    "Python3 -c 'x'", "node -e 'x'", "bash -c 'git push origin main'", "ls \$(pwd)",
)

val ShellPolicyTest by testSuite {
    testFixture { TemporaryDirectories() } closeWith { close() } asContextForEach {
        test("a native shell command that can't be fully checked never runs unasked under Full") {
            with(it) {
                val files = AgentFiles(Path(create("shell-policy").toFile().path))
                val store = FileStore(files, RoomSessions(inMemoryDatabase(files.home), fixedSources()))
                val agent = store.agents().single()
                val rules = FileTrustRules(files)
                val shell = PluginTools(listOf(ShellTool(HostBackend(listOf(File(files.agent(agent.id).toString())), Sources.system().dispatchers.io))))
                    .ownedBy(PluginInstanceId("kinuvo.exec")).tools.single()
                fun args(command: String) = buildJsonObject { put("command", JsonPrimitive(command)) }.toString()
                val policy = Policy(agent, rules, Tolerance.Full)

                for (command in UNCHECKABLE) assertIs<Verdict.Ask>(policy.decide(shell, args(command)), command)
                for (command in listOf("git push origin main", "ls -la", "/usr/bin/git status")) assertEquals(Verdict.Run, policy.decide(shell, args(command)), command)

                rules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("git push *"))) }
                for (command in UNCHECKABLE + listOf("/usr/bin/git push origin main", "GIT push origin main", "git -C . push origin main"))
                    assertIs<Verdict.Block>(policy.decide(shell, args(command)), command)
                assertEquals(Verdict.Run, policy.decide(shell, args("git status")))
            }
        }
    }
}
