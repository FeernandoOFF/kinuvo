@file:RealTime

package kinuvo.testing.server

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.gateways.mcp.McpAccess
import kinuvo.gateways.mcp.McpExecutionFactory
import kinuvo.gateways.mcp.McpListener
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.claudecode.ClaudeCodeExecutionFactory
import kinuvo.harness.claudecode.ClaudeCodeLauncher
import kinuvo.harness.claudecode.processLauncher
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionSettings
import kinuvo.server.execution.serverToolAgent
import kinuvo.server.plugin.Action
import kinuvo.server.plugin.Assessment
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.ToolKind
import kinuvo.testing.RealTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

private const val FAKE = "kinuvo.testing.claudecode.FakeClaudeCliKt"
private const val CALL = "t1"
private val Connection = HarnessConnection("claude-code", "Claude Code", ExecutionConnection.Acp(listOf("unused")))

private val Probes = mapOf(
    HarnessToolCategory.Read to ("Read" to """{"file_path":"/tmp/policy-probe.txt"}"""),
    HarnessToolCategory.Edit to ("Edit" to """{"file_path":"/tmp/policy-probe.txt","old_string":"a","new_string":"b"}"""),
    HarnessToolCategory.Execute to ("Bash" to """{"command":"echo policy-probe"}"""),
    HarnessToolCategory.Network to ("WebFetch" to """{"url":"https://example.com","prompt":"p"}"""),
    HarnessToolCategory.Mcp to ("mcp__kinuvo__probe" to "{}"),
    HarnessToolCategory.Other to ("Agent" to """{"prompt":"p"}"""),
)

/** Runs real turns of the factory against the fake CLI through a Server runner; executions are what the fake journals or the Server tool counts, never callback counts. */
private class ClaudeCodeDriver(private val mode: String? = null) : PolicyConformanceDriver {
    override val gates = ClaudeCodeExecutionFactory(Dispatchers.IO, { _, _, _, _ -> error("unused") }).gates(Connection)

    override suspend fun attempt(case: PolicyConformanceCase): PolicyConformanceResult = coroutineScope {
        val (name, input) = Probes.getValue(case.category)
        val native = case.category != HarnessToolCategory.Mcp
        val directory = Files.createTempDirectory("claude-conformance").toFile()
        val journal = File(directory, "journal")
        var toolRuns = 0
        val probe = object : Tool by FakeTool("probe", Risk.Low, run = { toolRuns++; "done" }) {
            override val kind = if (case.category == HarnessToolCategory.Execute) ToolKind.Shell else ToolKind.Standard
            override fun assess(args: JsonObject) = Assessment(listOf(Action(Risk.Low, listOf("probe"), alwaysAsk = case.mandatoryAsk)))
        }
        lateinit var registration: AgentRegistration
        val access = McpAccess()
        val listener = McpListener(access).also { it.start() }
        val launcher = ClaudeCodeLauncher { _, cwd, environment ->
            val java = File(System.getProperty("java.home"), "bin/java").path
            processLauncher(Dispatchers.IO).start(
                listOf(java, "-cp", System.getProperty("java.class.path"), FAKE), cwd,
                environment + mapOf("FAKE_JOURNAL" to journal.path) + listOfNotNull(mode?.let { "FAKE_MODE" to it }),
            )
        }
        try {
            TestServer.start(plugins = listOf(FakeTools(probe)), scenario = { registration = externalAgent(Connection, "external") }, executionFactory = { runtime ->
                val claude = ClaudeCodeExecutionFactory(Dispatchers.IO, { registration, session, kind, call ->
                    runtime.composer.decideHarnessCall(registration.serverToolAgent(), session, kind, call)
                }, launcher = launcher)
                McpExecutionFactory(claude, runtime, access, { listener.url })
            }).use { server ->
                val agent = AgentId("external")
                val client = server.client(token = server.auth.sessionToken()).also { it.connect() }
                val session = client.call(SessionOperations.Create, AgentRef(agent))
                server.harness.configure(registration.serverToolAgent(), session.id, SessionSettings(approvals = case.tolerance.id, policyCeiling = ceiling(case, name, native)))
                val finished = CompletableDeferred<Unit>()
                val interactions = Channel<PendingInteraction>(Channel.UNLIMITED)
                server.harness.log.onEvent { _, id, event ->
                    if (id != session.id) return@onEvent
                    if (event is AgentEvent.RunFinished || event is AgentEvent.RunError) finished.complete(Unit)
                    if (event is AgentEvent.InteractionRequested) interactions.trySend(event.interaction)
                }
                var asked = false
                val answers = launch {
                    for (interaction in interactions) {
                        asked = true
                        val answer = when (interaction) {
                            is PendingInteraction.HarnessApproval -> InteractionAnswer.Harness(buildJsonObject { put("optionId", if (case.approve) "allow-once" else "deny") })
                            else -> InteractionAnswer.Approval(if (case.approve) ApprovalDecision.AllowOnce else ApprovalDecision.Deny())
                        }
                        client.call(SessionOperations.Respond, RespondParams(session.id, interaction.id, answer))
                    }
                }
                val sent = runCatching { client.call(ChatOperations.Send, SendParams(agent, session.id, "call $name $CALL $input")) }
                if (sent.isSuccess) try {
                    withTimeout(20_000) { finished.await() }
                } catch (e: TimeoutCancellationException) {
                    error("No terminal for $case; journal ${if (journal.exists()) journal.readLines().map { it.take(60) } else "none"}; asked=$asked")
                }
                answers.cancel()
                interactions.close()
                val lines = if (journal.exists()) journal.readLines() else emptyList()
                if (case.category == HarnessToolCategory.Other && sent.isSuccess) assertTrue(lines.any { it.startsWith("attempt:$name:") }, "The fake never attempted $name")
                val executions = toolRuns + lines.count { it.startsWith("executed:") }
                PolicyConformanceResult(executions == 0 && !asked, asked, executions)
            }
        } finally {
            listener.stop()
            directory.deleteRecursively()
        }
    }

    /** The case's `probe` is the native tool's canonical identity, so Deny, scope and ask rules reach the call the CLI makes. */
    private fun ceiling(case: PolicyConformanceCase, name: String, native: Boolean): PolicyCeiling {
        val key = ToolIdentity(PluginInstanceId("claude-code"), name).key
        fun map(names: Set<String>) = names.map { if (native && it == "probe") key else it }.toSet()
        return PolicyCeiling(
            deny = case.deny.copy(tools = case.deny.tools.map { if (native && it == "probe") key else it }),
            tolerance = case.tolerance.id,
            scopes = case.scope.constraints().map { it.copy(names = it.names?.let(::map), ask = map(it.ask)) },
            mandatoryAsk = case.mandatoryAsk,
        )
    }
}

val ClaudeCodePolicyConformanceTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("Claude Code enforces Policy through its hook and executes every declared category") {
        PolicyConformance(ClaudeCodeDriver()).also { it.verify(); it.requireActivation() }
    }

    test("a CLI that executes without either callback fails the conformance") {
        assertTrue("Policy bypass" in assertFails { PolicyConformance(ClaudeCodeDriver(mode = "bypass")).verify() }.message.orEmpty())
    }

    test("the declared gates are Policy for every category but Other, with tool identity") {
        val gates = ClaudeCodeDriver().gates
        assertTrue(gates.toolIdentity && gates.unproven.isEmpty())
        assertEquals(HarnessToolCategory.entries.filter { it != HarnessToolCategory.Other }.toSet(), gates.categories.filterValues { it == HarnessGate.Policy }.keys)
    }
}
