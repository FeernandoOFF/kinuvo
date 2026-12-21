package kinuvo.testing.server

import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.mcp.McpOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import kinuvo.testing.harness.awaitCondition
import kinuvo.client.KinuvoClient
import kinuvo.harness.HarnessNativeToolCall
import kinuvo.harness.HarnessToolCall
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.session.SubscribeParams
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.session.HistoryParams
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.mcp.McpAppRef
import kinuvo.protocol.mcp.McpAppRequest
import kinuvo.protocol.mcp.McpAppToolRequest
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionParams
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.approval.approval
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.session.ToolCallId
import kinuvo.server.Policy
import kinuvo.server.plugin.ShellCommand
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.ToolKind
import kinuvo.server.plugin.string
import kinuvo.server.Tolerance
import kinuvo.server.Verdict
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** One tool policy path: a chat run's call and an MCP App's call to the same tool meet the same Approvals and Deny rules. */
private class ToolPolicyPathTestFixture {
    val deploy = FakeTool("deploy", Risk.High, reason = "Pushes to production") { "deployed" }
    val appCall = "app-call"

    fun KinuvoClient.entries(sessionId: SessionId) =
        events(SessionOperations.Updates).filter { it.sessionId == sessionId }.mapNotNull { (it.change as? SessionChange.Entry)?.entry }

    suspend inline fun <reified E : SessionEntry> ReceiveTurbine<SessionEntry>.awaitEntry(): E {
        while (true) (awaitItem() as? E)?.let { return it }
    }

    fun appRequest(session: SessionInfo) = McpAppToolRequest(McpAppRequest(AgentId("work"), session.id, ToolCallId(appCall)), "deploy")

    fun JsonObject.text() = getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
}

val ToolPolicyPathTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("unchecked shell commands cannot bypass policy even under Full") {
        TestServer.start().use { server ->
            val agent = server.harness.store.agents().single()
            val policy = Policy(agent, server.harness.trustRules, Tolerance.Full)
            val shell = object : Tool by FakeTool("shell") {
                override val kind = ToolKind.Shell
                override val identity = ToolIdentity(PluginInstanceId("test.tools"), "shell")
                override fun assess(args: JsonObject) = ShellCommand.parse(args.string("command")!!).assess(emptyList())
            }
            val commands = listOf(
                "julia -e 'println(1)'", "swift -e 'print(1)'", "kotlin -e 'println(1)'",
                "git -c core.pager='!sh -c \"git push\"' log", "git fetch --upload-pack script",
                "git rebase --exec script", "tar --to-command=script -xf a.tar", "tar -I script -tf a.tar", "rsync -e script a b",
                "socat - EXEC:script",
                """Rscript -e 'system("git push origin main")'""",
                """/usr/bin/ENV python3 -c 'import os; os.system("git push origin main")'""",
                "printf 'git push origin main' | Bash -o posix",
                "node --import 'data:text/javascript,process.exit(1)'", "node -r ./hook.js", "python3 -m module",
                "bash --unknown script.sh",
                "find . -prune -exec git push origin main \\;", "find . -execdir git push origin main '{}' +",
                "sudo -n git push origin main", "doas -n git push origin main", "FOO+=1 git push origin main",
                "printf 'push\\n' | xargs -I{} git {} origin main", "printf 'push\\n' | xargs --replace={} git {} origin main",
                "printf 'git push origin main\\n' | bash /dev/./stdin", "printf 'git push origin main\\n' | bash /dev/fd/00",
                "git \"pu\\\nsh\" origin main", "git [p]ush origin main", "git p?sh origin main", "git pu* origin main",
            )
            server.harness.trustRules.update(agent.id) { it.copy(deny = DenyRules(shell = listOf("git push *"))) }
            val literalCommands = listOf("ls -la", "git status", "cat file.txt", "grep -rn foo src", "cargo build", "npm test", "jq .",
                "true", "date", "unknown-program argument", "python3 script.py", "./gradlew test", "bash script.sh",
                "git switch -c topic", "git log -Stext", "git commit -m x", "tar -tf a.tar", "tar -czf a.tgz dir", "rsync -av a b", "rsync --version",
                "socat - TCP:localhost:8080")
            suspend fun literalsRun() {
                for (command in literalCommands) {
                    assertIs<Verdict.Run>(policy.decide(HarnessToolCall("Run", command)), command)
                    assertIs<Verdict.Run>(policy.decide(shell, buildJsonObject { put("command", command) }.toString()), command)
                }
            }
            literalsRun()
            for (command in commands) {
                assertIs<Verdict.Block>(policy.decide(HarnessToolCall("Run", command)), command)
                assertIs<Verdict.Block>(policy.decide(shell, buildJsonObject { put("command", command) }.toString()), command)
            }
            server.harness.trustRules.update(agent.id) { it.copy(deny = DenyRules()) }
            literalsRun()
            val bash = HarnessNativeToolCall(ToolIdentity(PluginInstanceId("claude-code"), "Bash"), HarnessToolCategory.Execute)
            for (command in commands) {
                assertIs<Verdict.Ask>(policy.decide(HarnessToolCall("Bash", command, native = bash)), command)
            }
            server.harness.trustRules.update(agent.id) { it.copy(deny = DenyRules(shell = listOf("git push *"))) }
            for (command in commands) assertIs<Verdict.Block>(policy.decide(HarnessToolCall("Bash", command, native = bash)), command)
            for (command in literalCommands) assertIs<Verdict.Run>(policy.decide(HarnessToolCall("Bash", command, native = bash)), command)
            server.harness.trustRules.update(agent.id) { it.copy(deny = DenyRules()) }
            for (command in commands) {
                val ask = assertIs<Verdict.Ask>(policy.decide(HarnessToolCall("Run", command)), command)
                assertTrue(ask.trustKeys.isEmpty(), command)
                val native = assertIs<Verdict.Ask>(policy.decide(shell, buildJsonObject { put("command", command) }.toString()), command)
                assertTrue(native.trustKeys.isEmpty(), command)
            }
        }
    }

    testFixture { ToolPolicyPathTestFixture() } asContextForEach {
        test("an approval is asked answered and committed for chat and mcp app calls alike", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    lateinit var session: SessionInfo
                    val server = TestServer.start(
                        plugins = listOf(FakeTools(deploy)),
                        script = { on("deploy") { toolCall("deploy"); reply("Done") } },
                        scenario = {
                            val work = agent("work")
                            withoutDefaultAgent()
                            session = session(work) { entry(SessionEntry.ToolResult(ToolCallId(appCall), "deploy", "", app = McpAppRef("server", "ui://deploy", "hash"))) }
                        },
                    )
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client().also { it.connect() }
                            val approvals = client.events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Item)?.event?.approval }
                            approvals.test {
                                client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("work"), session.id))
                                client.call(ChatOperations.Send, SendParams(AgentId("work"), session.id, "please deploy"))
                                val chat = awaitItem()
                                assertEquals("deploy", chat.toolCallName)
                                assertEquals("Pushes to production", chat.reason)
                                client.entries(session.id).test {
                                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, chat.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                                    assertEquals("deployed", awaitEntry<SessionEntry.ToolResult>().output)
                                    assertEquals("Done", awaitEntry<SessionEntry.AssistantMessage>().text)
                                    cancelAndIgnoreRemainingEvents()
                                }
                                awaitCondition("the run to end", 5.seconds) { client.call(SessionOperations.Get, SessionParams(AgentId("work"), session.id)).status == SessionStatus.Idle }

                                val app = async { client.call(McpOperations.AppCallTool, appRequest(session)) }
                                val fromApp = awaitItem()
                                assertEquals("Pushes to production", fromApp.reason)
                                assertEquals(chat.identity, fromApp.identity)
                                assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, fromApp.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                                val result = app.await()
                                assertEquals("deployed", result.text())
                                assertEquals(false, result.getValue("isError").jsonPrimitive.boolean)
                                cancelAndIgnoreRemainingEvents()
                            }
                            val results = client.call(SessionOperations.History, HistoryParams(AgentId("work"), session.id, 100)).map { it.entry }.filterIsInstance<SessionEntry.ToolResult>()
                            assertEquals(listOf(appCall, "call-0"), results.map { it.id.value }.sorted())
                            assertEquals("deployed", results.single { it.id.value == "call-0" }.output)
                        }
                    }
                }
            }
        }

        test("a deny rule blocks chat and mcp app calls without an approval", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    lateinit var session: SessionInfo
                    val server = TestServer.start(
                        plugins = listOf(FakeTools(deploy)),
                        script = { on("deploy") { toolCall("deploy"); reply("Blocked") } },
                        scenario = {
                            val work = agent("work")
                            withoutDefaultAgent()
                            session = session(work) { entry(SessionEntry.ToolResult(ToolCallId(appCall), "deploy", "", app = McpAppRef("server", "ui://deploy", "hash"))) }
                        },
                    )
                    server.use {
                        withContext(Dispatchers.Default) {
                            server.harness.trustRules.update(AgentId("work")) { it.copy(deny = DenyRules(tools = listOf("deploy"))) }
                            val client = server.client().also { it.connect() }
                            val approvals = client.events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Item)?.event?.approval }
                            approvals.test {
                                client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("work"), session.id))
                                client.entries(session.id).test {
                                    client.call(ChatOperations.Send, SendParams(AgentId("work"), session.id, "please deploy"))
                                    val chat = awaitEntry<SessionEntry.ToolResult>()
                                    assertTrue(chat.isError && "Deny rule" in chat.output, chat.output)
                                    assertEquals("Blocked", awaitEntry<SessionEntry.AssistantMessage>().text)
                                    cancelAndIgnoreRemainingEvents()
                                }
                                val result = client.call(McpOperations.AppCallTool, appRequest(session))
                                assertTrue(result.getValue("isError").jsonPrimitive.boolean)
                                assertTrue("Deny rule" in result.text(), result.text())
                                expectNoEvents()
                                cancelAndIgnoreRemainingEvents()
                            }
                            assertNull(client.call(SessionOperations.History, HistoryParams(AgentId("work"), session.id, 100)).map { it.entry }.filterIsInstance<SessionEntry.ToolResult>().firstOrNull { it.output == "deployed" })
                        }
                    }
                }
            }
        }
    }
}
