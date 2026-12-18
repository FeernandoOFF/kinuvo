@file:RealTime

package kinuvo.testing.server

import kinuvo.testing.RealTime
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.*
import kinuvo.harness.remote.RemoteExecutionFactory
import kinuvo.server.remote.SdkRemote
import kotlinx.coroutines.channels.Channel
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.runtime.Credential
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.mcp.McpAppRef
import kinuvo.protocol.mcp.McpAppRequest
import kinuvo.protocol.mcp.McpAppToolRequest
import kinuvo.protocol.mcp.McpOperations
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.throwing
import kinuvo.protocol.board.TaskError
import kinuvo.protocol.board.TaskInfo
import kinuvo.protocol.board.TaskStatus
import kinuvo.server.Tolerance
import kinuvo.server.plugin.Action
import kinuvo.server.plugin.Assessment
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.ToolKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlin.test.*

val RemotePolicyConformanceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("grant Sessions refuse automation that cannot preserve their ceiling") {
        val agent = AgentId("source")
        TestServer.start(scenario = {
            agent("source") { it.copy(approvals = "full", tools = listOf(ToolNames.SCHEDULE, ToolNames.WORKFLOWS, ToolNames.TASKS)) }
        }).use { source ->
            val existing = throwing<TaskError, TaskInfo> { source.harness.tasks.create("Existing", assignee = AgentId("")) }
            val taskId = existing.id
            throwing<TaskError, TaskInfo> { source.harness.tasks.update(taskId, status = TaskStatus.Done, assignee = agent) }
            val before = source.harness.tasks.all(includeDone = true)
            source.script.on {
                toolCall(ToolNames.SCHEDULE, """{"action":"create","name":"Later","prompt":"Run later","every":"1h"}""")
                toolCall(ToolNames.WORKFLOWS, """{"action":"run","id":"other","wait_seconds":0}""")
                toolCall(ToolNames.TASKS, """{"action":"create","title":"Explicit","assignee":"source"}""")
                toolCall(ToolNames.TASKS, """{"action":"create","title":"Default"}""")
                toolCall(ToolNames.TASKS, """{"action":"create","title":"Ask @source"}""")
                toolCall(ToolNames.TASKS, """{"action":"update","id":"$taskId","status":"todo"}""")
                reply("done")
            }
            val token = source.runtime.remoteLinks.grant(ExposureGrant("origin", setOf(agent)))
            val remote = source.client(token = token).also { it.connect() }
            val ceiling = PolicyCeiling(tolerance = "full")
            val session = remote.call(ExecutionOperations.RemoteCreate, RemoteCreateParams(agent, ceiling)).id
            val finished = CompletableDeferred<Unit>()
            source.harness.log.onEvent { _, id, event ->
                if (id == session && (event is AgentEvent.RunFinished || event is AgentEvent.RunError)) finished.complete(Unit)
            }
            remote.call(ExecutionOperations.RemoteSend, RemoteSendParams(SendParams(agent, session, "launch", submissionId = "one"), ceiling))
            withTimeout(10_000) { finished.await() }
            val results = source.harness.store.entries(agent, session).filterIsInstance<SessionEntry.ToolResult>()
            assertEquals(6, results.size)
            assertTrue(results.all { it.isError && "cannot enforce the inherited Policy ceiling" in it.output })
            assertEquals(before, source.harness.tasks.all(includeDone = true))
        }
    }

    test("grant Sessions refuse Reminders mutations a Task provider could dispatch") {
        var executions = 0
        val agent = AgentId("source")
        TestServer.start(plugins = listOf(FakeTools(FakeTool("reminders_create") { executions++; "done" }, FakeTool("reminders_update") { executions++; "done" })), scenario = {
            agent("source") { it.copy(approvals = "full") }
        }).use { source ->
            source.script.on {
                toolCall("reminders_create", """{"title":"Pay rent"}""")
                toolCall("reminders_update", """{"id":"r1","done":false}""")
                reply("done")
            }
            val token = source.runtime.remoteLinks.grant(ExposureGrant("origin", setOf(agent)))
            val remote = source.client(token = token).also { it.connect() }
            val ceiling = PolicyCeiling(tolerance = "full")
            val session = remote.call(ExecutionOperations.RemoteCreate, RemoteCreateParams(agent, ceiling)).id
            val finished = CompletableDeferred<Unit>()
            source.harness.log.onEvent { _, id, event ->
                if (id == session && (event is AgentEvent.RunFinished || event is AgentEvent.RunError)) finished.complete(Unit)
            }
            remote.call(ExecutionOperations.RemoteSend, RemoteSendParams(SendParams(agent, session, "remind", submissionId = "one"), ceiling))
            withTimeout(10_000) { finished.await() }
            val results = source.harness.store.entries(agent, session).filterIsInstance<SessionEntry.ToolResult>()
            assertEquals(2, results.size)
            assertTrue(results.all { it.isError && "cannot enforce the inherited Policy ceiling" in it.output })
            assertEquals(0, executions)
        }
    }

    test("grant credentials refuse other indirect run launchers") {
        TestServer.start(scenario = { agent("source") }).use { source ->
            val token = source.runtime.remoteLinks.grant(ExposureGrant("origin", setOf(AgentId("source"))))
            for (method in listOf("task.create", "task.update", "routine.create", "routine.update", "routine.run",
                "teams.create", "teams.send", "device.push")) {
                val result = source.runtime.operations.invoke(method, JsonObject(emptyMap()), Credential(token))
                assertEquals(WireErrorCode.Forbidden, assertIs<Outcome.Failed>(result).error.code, method)
            }
        }
    }

    test("MCP App callbacks in grant Sessions enforce the confirmed origin ceiling") {
        var executions = 0
        val agent = AgentId("source")
        TestServer.start(plugins = listOf(FakeTools(FakeTool("deploy") { executions++; "done" })), scenario = {
            agent("source") { it.copy(approvals = "full") }
        }).use { source ->
            val token = source.runtime.remoteLinks.grant(ExposureGrant("origin", setOf(agent)))
            val remote = source.client(token = token).also { it.connect() }
            val owner = source.client().also { it.connect() }
            for (ceiling in listOf(
                PolicyCeiling(DenyRules(tools = listOf("deploy")), "full"),
                PolicyCeiling(tolerance = "full", scopes = listOf(PolicyScope(names = setOf("memory")))),
            )) {
                val confirmed = remote.call(ExecutionOperations.RemotePolicy, RemotePolicyParams(agent, ceiling))
                assertTrue(confirmed.enforced)
                val session = remote.call(ExecutionOperations.RemoteCreate, RemoteCreateParams(agent, ceiling)).id
                val call = ToolCallId("app")
                source.harness.log.append(agent, session, SessionEntry.ToolResult(call, "show_app", "",
                    app = McpAppRef("server", "ui://deploy", "hash")))
                val result = owner.call(McpOperations.AppCallTool, McpAppToolRequest(McpAppRequest(agent, session, call), "deploy"))
                assertTrue(result.getValue("isError").jsonPrimitive.boolean)
                assertEquals(0, executions)
                assertTrue(source.harness.log.pending(session).isEmpty())
            }
        }
    }

    test("confirmed Remote ceiling executes each category and cannot weaken source Policy") {
        var sourceTolerance = Tolerance.Full
        var sourceDeny = DenyRules()
        val driver = object : PolicyConformanceDriver {
            override val gates = RemoteExecutionFactory(SdkRemote({ error("unused") }, "origin")).gates(HarnessConnection("remote", "Remote", ExecutionConnection.Remote("source")))
            override suspend fun attempt(case: PolicyConformanceCase): PolicyConformanceResult = coroutineScope {
                var executions = 0
                var asked = false
                val tool = object : Tool by FakeTool("probe", Risk.Low, run = { executions++; "done" }) {
                    override val kind = if (case.category == HarnessToolCategory.Execute) ToolKind.Shell else ToolKind.Standard
                    override fun assess(args: JsonObject) = Assessment(listOf(Action(Risk.Low, listOf("probe"))))
                }
                TestServer.start(plugins = listOf(FakeTools(tool)), script = {
                    on { toolCall("probe", """{"command":"echo policy-probe"}"""); reply("done") }
                }, scenario = { agent("source") { it.copy(approvals = sourceTolerance.id) } }).use { source ->
                    val agent = AgentId("source")
                    source.harness.trustRules.update(agent) { it.copy(deny = sourceDeny) }
                    val token = source.runtime.remoteLinks.grant(ExposureGrant("origin", setOf(agent)))
                    val ceiling = PolicyCeiling(case.deny, case.tolerance.id, case.scope.constraints(), case.mandatoryAsk)
                    val url = source.listen()
                    val factory = RemoteExecutionFactory(SdkRemote({ SaveRemoteLink("source", url, token) }, "origin"))
                    val finished = CompletableDeferred<Unit>()
                    val interactions = Channel<PendingInteraction>(Channel.UNLIMITED)
                    val store = object : RunStore {
                        private var cursor: RemoteCursor? = null
                        override suspend fun append(runId: RunId, entries: List<SessionEntry>) {}
                        override suspend fun remoteCursor() = cursor
                        override suspend fun commitRemote(commits: List<RemoteCommit>, cursor: RemoteCursor) { this.cursor = cursor }
                    }
                    val binding = SessionBinding.of(SessionId("origin"), object : ExecutionSink {
                        override suspend fun commit(entries: List<SessionEntry>) {}
                        override suspend fun publish(event: AgentEvent) {}
                    }, HarnessSink { event ->
                        if (event is HarnessEvent.TurnTerminal) finished.complete(Unit)
                        if (event is HarnessEvent.Output) {
                            val output = event.event
                            if (output is AgentEvent.InteractionRequested) interactions.send(output.interaction)
                        }
                    }, store, this, policyCeiling = { ceiling })
                    val session = factory.open(HarnessConnection("remote", "Remote", ExecutionConnection.Remote("source")),
                        AgentRegistration(AgentId("alias"), "Alias", "remote", remoteAgentId = "source"), binding)
                    val answers = launch {
                        for (interaction in interactions) if (interaction is PendingInteraction.Approval) {
                            asked = true
                            session.respond(interaction.id, InteractionAnswer.Approval(if (case.approve) ApprovalDecision.AllowOnce else ApprovalDecision.Deny()))
                        }
                    }
                    try {
                        session.submit(ExecutionInput("probe", runId = RunId("one"), submissionId = "one"), SteeringSource.None)
                        withTimeout(10_000) { finished.await() }
                    } finally { session.close(); answers.cancel(); interactions.close() }
                    PolicyConformanceResult(executions == 0 && !asked, asked, executions)
                }
            }
        }
        PolicyConformance(driver).also { it.verify(); it.requireActivation() }
        sourceTolerance = Tolerance.Strict
        val strict = driver.attempt(PolicyConformanceCase(HarnessToolCategory.Read))
        assertTrue(strict.asked && strict.executions == 0)
        sourceTolerance = Tolerance.Full
        sourceDeny = DenyRules(tools = listOf("probe"))
        for (approve in listOf(false, true)) {
            val denied = driver.attempt(PolicyConformanceCase(HarnessToolCategory.Read, approve = approve))
            assertTrue(denied.refused && !denied.asked && denied.executions == 0)
        }
    }
}
