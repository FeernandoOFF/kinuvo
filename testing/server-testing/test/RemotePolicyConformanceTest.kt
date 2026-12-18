package kinuvo.testing.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessToolCategory
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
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
    test("confirmed Remote ceiling executes each category and cannot weaken source Policy") {
        var sourceTolerance = Tolerance.Full
        var sourceDeny = DenyRules()
        val driver = object : PolicyConformanceDriver {
            override val gates = HarnessGates.BuiltIn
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
                    val client = source.client(token = token)
                    client.connect()
                    val ceiling = PolicyCeiling(case.deny, case.tolerance.id, case.scope.constraints(), case.mandatoryAsk)
                    val confirmed = client.call(ExecutionOperations.RemotePolicy, RemotePolicyParams(agent, ceiling))
                    assertEquals(RemotePolicyConfirmation(ceiling, true), confirmed)
                    val session = client.call(ExecutionOperations.RemoteCreate, RemoteCreateParams(agent, ceiling)).id
                    val finished = CompletableDeferred<Unit>()
                    source.harness.log.onEvent { _, id, event ->
                        if (id == session && (event is AgentEvent.RunFinished || event is AgentEvent.RunError)) finished.complete(Unit)
                        if (id == session && event is AgentEvent.InteractionRequested && event.interaction is PendingInteraction.Approval) {
                            asked = true
                            launch {
                                client.call(ExecutionOperations.RemoteAnswer, RemoteAnswerParams(agent,
                                    RespondParams(session, event.interaction.id, InteractionAnswer.Approval(if (case.approve) ApprovalDecision.AllowOnce else ApprovalDecision.Deny()))))
                            }
                        }
                    }
                    run {
                        client.call(ExecutionOperations.RemoteSend, RemoteSendParams(SendParams(agent, session, "probe", submissionId = "one"), ceiling))
                        withTimeout(10_000) { finished.await() }
                    }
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
