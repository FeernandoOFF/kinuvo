package kinuvo.server

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.server.plugin.CoreTool
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.toolSpec
import kinuvo.protocol.tool.ToolNames
import kotlinx.serialization.json.JsonObject
import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.execution.PolicyScope
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessNativeToolCall
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.HarnessVerdict
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.tool.ToolGroup
import kinuvo.protocol.session.SessionId
import kinuvo.server.tools.ToolScope
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertIs

val PolicyTest by testSuite {
    testFixture { TestHome() } asContextForEach {
        fun TestHome.policy(tolerance: Tolerance, scope: ToolScope = ToolScope.All, session: SessionTrust.Scope? = null) =
            Policy(agent, trustRules, tolerance, session, scope)

        test("automation cannot launch work outside a Session ceiling") {
            with(it) {
                val policy = Policy(agent, trustRules, Tolerance.Full, ceiling = PolicyCeiling(tolerance = "full"))
                for ((name, actions) in mapOf(ToolNames.WORKFLOWS to listOf("save", "run", "retry"),
                    ToolNames.SCHEDULE to listOf("create", "update", "resume", "run"),
                    ToolNames.TASKS to listOf("create", "update"))) {
                    val tool = object : CoreTool {
                        override val identity = ToolIdentity(PluginInstanceId("kinuvo.core"), name)
                        override val descriptor = toolSpec(name, "Automation")
                        override suspend fun execute(args: JsonObject) = error("Must not execute")
                    }
                    for (action in actions) assertIs<Verdict.Block>(policy.decide(tool, """{"action":"$action"}"""))
                }
                for (name in listOf("reminders_create", "reminders_update")) {
                    val aliased = object : Tool {
                        override val identity = ToolIdentity(PluginInstanceId("acme.reminders"), name)
                        override val descriptor = toolSpec("reminders__acme__$name", "Reminders")
                        override suspend fun execute(args: JsonObject) = error("Must not execute")
                    }
                    assertIs<Verdict.Block>(policy.decide(aliased, "{}"))
                }
            }
        }

        test("external calls and admission enforce inherited ceilings") {
            with(it) {
                val call = HarnessToolCall("Run", "git status")
                fun inherited(ceiling: PolicyCeiling) = Policy(agent, trustRules, Tolerance.Full, ceiling = ceiling)
                assertIs<Verdict.Ask>(inherited(PolicyCeiling(tolerance = "strict")).decide(call))
                assertIs<Verdict.Block>(inherited(PolicyCeiling(DenyRules(shell = listOf("git *")), "full")).decide(call))
                for (ceiling in listOf(
                    PolicyCeiling(DenyRules(tools = listOf("memory")), "full"),
                    PolicyCeiling(tolerance = "full", scopes = listOf(PolicyScope(names = setOf("memory")))),
                    PolicyCeiling(tolerance = "full", mandatoryAsk = true),
                )) {
                    assertIs<Verdict.Block>(inherited(ceiling).decide(call))
                    assertNotNull(inherited(ceiling).admission(HarnessGates.BuiltIn.copy(toolIdentity = false)))
                }
            }
        }

        test("an external call runs only under full tolerance") {
            with(it) {
                val call = HarnessToolCall("Edit file", null)
                assertEquals(
                    mapOf(Tolerance.Strict to false, Tolerance.Default to false, Tolerance.Relaxed to false, Tolerance.Full to true),
                    Tolerance.entries.associateWith { t -> policy(t).decide(call) == Verdict.Run },
                )
                assertEquals(emptyList(), assertIs<Verdict.Ask>(policy(Tolerance.Relaxed).decide(call)).trustKeys)
            }
        }

        test("a Deny rule refuses an external shell command even under full tolerance") {
            with(it) {
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("git push *"))) }
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", "git push origin main")))
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Run", "git status")))
            }
        }

        test("literal external commands run under Full with unrelated Deny rules") {
            with(it) {
                for (deny in listOf(emptyList(), listOf("git push *"))) {
                    trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = deny)) }
                    for (line in listOf("cargo build", "npm test", "jq .", "true", "date", "unknown-program argument",
                        "python3 script.py", "./gradlew test", "bash script.sh", "> output")) {
                        assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Run", line)), line)
                    }
                }
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("cargo *"))) }
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", "cargo build")))
            }
        }

        test("a Server Deny rule and a built-in block refuse external commands") {
            with(it) {
                trustRules.updateServer { r -> r.copy(deny = DenyRules(shell = listOf("curl *"))) }
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", "curl https://example.com")))
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", "rm -rf ~/")))
            }
        }

        test("trust rules never lift an external call") {
            with(it) {
                val session = SessionTrust().scope(SessionId("s"))
                trustRules.update(agent.id) { r -> r.copy(shell = listOf("ls"), trusted = listOf("Edit")) }
                session.update { r -> r.copy(shell = listOf("ls")) }
                assertIs<Verdict.Ask>(policy(Tolerance.Relaxed, session = session).decide(HarnessToolCall("Edit", "ls -la")))
            }
        }

        test("a narrowed scope refuses an external call and a ceiling caps it") {
            with(it) {
                val call = HarnessToolCall("Run", "ls")
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.only("web_search")).decide(call))
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.All.child(ToolScope.only("web_search"))).decide(call))
                assertIs<Verdict.Ask>(policy(Tolerance.Full, ToolScope(ceiling = Tolerance.Relaxed)).decide(call))
            }
        }

        test("an external command that can't be checked never runs unasked") {
            with(it) {
                for (call in listOf(HarnessToolCall("Run", null, executes = true), HarnessToolCall("Run", "bash -lc 'git push origin main'"), HarnessToolCall("Run", "\$GIT push origin main")))
                    assertIs<Verdict.Ask>(policy(Tolerance.Full).decide(call), call.toString())
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("git push *"))) }
                for (call in listOf(HarnessToolCall("Run", null, executes = true), HarnessToolCall("Run", "bash -lc 'git push origin main'"), HarnessToolCall("Run", "eval \"git push origin main\"")))
                    assertIs<Verdict.Block>(policy(Tolerance.Full).decide(call), call.toString())
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Run", "git status")))
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Edit file")))
            }
        }

        test("paths and git global options don't hide a command from a Deny rule") {
            with(it) {
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("git push *"))) }
                for (line in listOf("/usr/bin/git push origin main", "git -C . push origin main", "git -C. push origin main", "git -c user.name=x push origin main",
                    "git --git-dir=.git --work-tree . push origin main", "git --no-pager push origin main", "git --frobnicate push origin main", "env /usr/bin/git push origin main"))
                    assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", line)), line)
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Run", "/usr/bin/git -C . status")))
            }
        }

        test("other shells and inline interpreters never run unasked") {
            with(it) {
                val lines = listOf("cmd.exe /c \"git push origin main\"", "cmd /c dir", "CMD.EXE /c dir", "PowerShell.exe -Command ls", "powershell.exe -Command git push origin main", "pwsh -c ls",
                    "python3.12 -c 'import os'", "python -c 'print(1)'", "node -e 'x'", "perl -e 'x'", "ruby -e 'x'", "source ./x.sh", ". ./x.sh", "eval ls")
                for (line in lines) assertIs<Verdict.Ask>(policy(Tolerance.Full).decide(HarnessToolCall("Run", line)), line)
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("git push *"))) }
                for (line in lines) assertIs<Verdict.Block>(policy(Tolerance.Full).decide(HarnessToolCall("Run", line)), line)
            }
        }

        val bash = ToolIdentity(PluginInstanceId("claude-code"), "Bash")
        val read = ToolIdentity(PluginInstanceId("claude-code"), "Read")
        fun execute(command: String?, identity: ToolIdentity = bash, executes: Boolean = command != null) =
            HarnessToolCall("Bash", command, executes, HarnessNativeToolCall(identity, HarnessToolCategory.Execute))
        fun read(path: String? = "a.txt", identity: ToolIdentity = read) =
            HarnessToolCall("Read", native = HarnessNativeToolCall(identity, HarnessToolCategory.Read, path = path))

        test("a native call meets identity Deny rules by canonical key and local id") {
            with(it) {
                for (rule in listOf(bash.key, "Bash")) {
                    trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(tools = listOf(rule))) }
                    assertIs<Verdict.Block>(policy(Tolerance.Full).decide(execute("ls")), rule)
                    assertEquals(Verdict.Run, policy(Tolerance.Full).decide(read()), rule)
                }
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(tools = listOf("deploy"))) }
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(execute("ls")))
            }
        }

        val patch = ToolIdentity(PluginInstanceId("codex"), "apply_patch")
        fun edit(paths: List<String>, path: String? = null, identity: ToolIdentity = patch) =
            HarnessToolCall("apply_patch", native = HarnessNativeToolCall(identity, HarnessToolCategory.Edit, path = path, paths = paths))

        test("a multi-path native call is decided as a whole and malformed paths are refused") {
            with(it) {
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(edit(listOf("a.txt", "b/c.txt"))))
                assertIs<Verdict.Ask>(policy(Tolerance.Relaxed).decide(edit(listOf("a.txt", "b.txt"))))
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(edit(listOf("a.txt", " "))))
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(edit(listOf("a.txt"), path = "a.txt")))
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(tools = listOf("apply_patch"))) }
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(edit(listOf("a.txt", "b.txt"))))
            }
        }

        test("a native call follows the Tool scope by identity") {
            with(it) {
                assertEquals(Verdict.Run, policy(Tolerance.Full, ToolScope.only(read.key)).decide(read()))
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.only(read.key)).decide(execute("ls")))
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.only("shell")).decide(execute("ls")))
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.All.child(ToolScope.only(read.key))).decide(read(identity = ToolIdentity(PluginInstanceId("claude-code"), "Glob"))))
                assertEquals(Verdict.Run, policy(Tolerance.Full, ToolScope.All.child(ToolScope.only(read.key))).decide(read()))
                assertEquals(Verdict.Run, policy(Tolerance.Full, ToolScope.groups(ToolGroup.Exec)).decide(execute("ls")))
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.groups(ToolGroup.External)).decide(execute("ls")))
                assertIs<Verdict.Block>(policy(Tolerance.Full, ToolScope.groups(ToolGroup.External)).decide(read()))
            }
        }

        test("inherited ceilings cap native calls and mandatory asks become Asks") {
            with(it) {
                fun inherited(ceiling: PolicyCeiling) = Policy(agent, trustRules, Tolerance.Full, ceiling = ceiling)
                assertEquals(Verdict.Run, inherited(PolicyCeiling(tolerance = "full")).decide(read()))
                assertIs<Verdict.Ask>(inherited(PolicyCeiling(tolerance = "relaxed")).decide(read()))
                assertIs<Verdict.Block>(inherited(PolicyCeiling(DenyRules(tools = listOf(bash.key)), "full")).decide(execute("ls")))
                assertIs<Verdict.Block>(inherited(PolicyCeiling(tolerance = "full", scopes = listOf(PolicyScope(names = setOf("memory"))))).decide(read()))
                assertIs<Verdict.Ask>(inherited(PolicyCeiling(tolerance = "full", mandatoryAsk = true)).decide(read()))
                assertIs<Verdict.Ask>(inherited(PolicyCeiling(tolerance = "full", scopes = listOf(PolicyScope(ask = setOf(read.key))))).decide(read()))
            }
        }

        test("a scope ask and Strict make a native call wait, and a ceiling caps the tolerance") {
            with(it) {
                assertIs<Verdict.Ask>(policy(Tolerance.Full, ToolScope.All.child(ToolScope(ask = setOf("Read")))).decide(read()))
                assertIs<Verdict.Ask>(policy(Tolerance.Strict).decide(read()))
                assertIs<Verdict.Ask>(policy(Tolerance.Full, ToolScope(ceiling = Tolerance.Relaxed)).decide(read()))
            }
        }

        test("a native call is never lifted by risk or Trust rules") {
            with(it) {
                val session = SessionTrust().scope(SessionId("s"))
                trustRules.update(agent.id) { r -> r.copy(shell = listOf("ls"), trusted = listOf(read.key, "Read")) }
                session.update { r -> r.copy(shell = listOf("ls"), trusted = listOf(read.key)) }
                for (tolerance in listOf(Tolerance.Default, Tolerance.Relaxed)) for (call in listOf(execute("ls"), read())) {
                    val ask = assertIs<Verdict.Ask>(policy(tolerance, session = session).decide(call))
                    assertEquals(emptyList(), ask.trustKeys)
                    assertEquals(Risk.High, ask.assessment.risk)
                }
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(execute("ls")))
            }
        }

        test("a native Execute is checked like a shell command") {
            with(it) {
                assertIs<Verdict.Ask>(policy(Tolerance.Full).decide(execute("bash -lc 'git push origin main'")))
                trustRules.update(agent.id) { r -> r.copy(deny = DenyRules(shell = listOf("git push *"))) }
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(execute("git push origin main")))
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(execute("bash -lc 'git push origin main'")))
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(execute("git status")))
                assertIs<Verdict.Block>(policy(Tolerance.Full).decide(execute("rm -rf ~/")))
            }
        }

        test("a malformed native call is denied, not decided as an anonymous one") {
            with(it) {
                val tool = HarnessNativeToolCall(bash, HarnessToolCategory.Execute)
                val calls = listOf(
                    execute(null, executes = true), execute(null), execute("  "), execute("ls", executes = false),
                    HarnessToolCall("Bash", "ls", true, tool.copy(category = HarnessToolCategory.Read)),
                    HarnessToolCall("Read", null, true, tool.copy(category = HarnessToolCategory.Read)),
                    read(path = " "), HarnessToolCall("Fetch", native = tool.copy(category = HarnessToolCategory.Network, url = "")),
                )
                for (call in calls) assertIs<Verdict.Block>(policy(Tolerance.Full).decide(call), call.toString())
                assertEquals(Verdict.Run, policy(Tolerance.Full).decide(HarnessToolCall("Fetch", native = tool.copy(category = HarnessToolCategory.Network, url = "https://example.com"))))
            }
        }

        test("verdicts map to harness verdicts") {
            with(it) {
                assertEquals(HarnessVerdict.Allow, Verdict.Run.toHarness())
                assertEquals(HarnessVerdict.Deny("no"), Verdict.Block("no").toHarness())
                assertEquals(HarnessVerdict.Ask, policy(Tolerance.Default).decide(HarnessToolCall("Run")).toHarness())
            }
        }
    }
}
