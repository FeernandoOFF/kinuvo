package kinuvo.server

import kinuvo.server.ApprovalsTestFixture.FakeTool
import kinuvo.server.ApprovalsTestFixture.FakeShell

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.protocol.approval.InteractionId
import kinuvo.testing.server.AgentRun
import kinuvo.server.plugin.toolSpec
import kinuvo.harness.Agent
import kinuvo.server.plugin.ScreenGate
import kinuvo.server.plugin.ShellCommand
import kinuvo.testing.harness.*

import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.approval.approval
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.DenyRules
import kinuvo.protocol.approval.TrustRules

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kinuvo.server.plugin.Tool
import kinuvo.server.plugin.string
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kinuvo.server.plugin.readText
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class ApprovalsTestFixture {
    val home = TestHome()
    val store = home.store
    val base = home.agent
    fun agent(mode: String = "default") = base.copy(config = base.config.copy(approvals = mode))
    fun policy(a: Agent) = ApprovalPolicy(a, home.trustRules)

    class FakeTool(name: String, override val risk: Risk) : Tool {
        var calls = 0
        override val identity get() = kinuvo.protocol.plugin.ToolIdentity(kinuvo.protocol.plugin.PluginInstanceId("test.tools"), descriptor.name)
        override val descriptor = toolSpec(name, "fake")
        override suspend fun execute(args: JsonObject): String { calls++; return "ran" }
    }

    suspend fun ApprovalPolicy.asks(tool: Tool, args: String = "{}") = decide(tool, args) is Verdict.Ask

    class FakeShell : Tool {
        override val kind = kinuvo.server.plugin.ToolKind.Shell
        override val identity get() = kinuvo.protocol.plugin.ToolIdentity(kinuvo.protocol.plugin.PluginInstanceId("test.tools"), descriptor.name)
        override val descriptor = toolSpec("shell", "fake")
        override fun assess(args: JsonObject) = ShellCommand.parse(args.string("command")!!).assess(listOf("/work"))
        override suspend fun execute(args: JsonObject) = "ran"
    }

    /** Runs one turn where the model calls [tool] once, answering the Approval with [decision]. */
    suspend fun kotlinx.coroutines.test.TestScope.turn(tool: FakeTool, decision: ApprovalDecision?): List<AgentEvent> {
        var step = 0
        val model = scriptedModel { _, _ ->
            if (step++ == 0) flowOf(StreamFrame.ToolCallComplete("c$step-${tool.calls}", tool.descriptor.name, "{}"), StreamFrame.End())
            else flowOf(StreamFrame.TextDelta("done"), StreamFrame.End())
        }
        val broker = ApprovalBroker()
        val a = agent()
        val session = store.createSession(a.id, "")
        val events = Channel<AgentEvent>(Channel.UNLIMITED)
        val job = launch { AgentRun(a, store, model, listOf(tool), approvals = Approvals(policy(a), broker)).run(session.id, "go").collect { events.send(it) } }
        val seen = mutableListOf<AgentEvent>()
        while (true) {
            val e = events.receive()
            seen += e
            val approval = e.approval
            if (approval != null) {
                if (decision == null) { job.cancel(); break }
                broker.respond(approval.id, decision)
            }
            if (e is AgentEvent.RunFinished || e is AgentEvent.RunError) break
        }
        job.join()
        lastEntries = store.entries(a.id, session.id)
        return seen
    }

    var lastEntries: List<SessionEntry> = emptyList()
}

val ApprovalsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ApprovalsTestFixture() } asContextForEach {
        test("takeover during pending approval requires fresh observation", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val gate = ScreenGate()
                    var ran = false
                    val tool = object : Tool {
                        override val identity = kinuvo.protocol.plugin.ToolIdentity(kinuvo.protocol.plugin.PluginInstanceId("test.tools"), "screen")
                        override val descriptor = toolSpec("screen", "screen action")
                        override val risk = Risk.High
                        override suspend fun bind(args: JsonObject): suspend () -> Unit {
                            val generation = gate.state.value.generation
                            return { check(gate.state.value.generation == generation) { "capture again" } }
                        }
                        override suspend fun execute(args: JsonObject): String { ran = true; return "ran" }
                    }
                    val broker = Broker<ApprovalDecision>()
                    val executor = kinuvo.server.tools.ToolService(listOf(tool), approvals = Approvals(policy(agent()), broker))
                    val result = executor.invoke(SessionEntry.ToolCall(ToolCallId("call"), "screen", "{}"), kinuvo.harness.ToolTurn(emit = { event ->
                        if (event.approval != null) {
                            val held = gate.acquire("device", 0)
                            gate.release("device", held.generation)
                            broker.respond(event.approval!!.id, ApprovalDecision.AllowOnce)
                        }
                    }))
                    assertTrue(result.isError)
                    assertTrue(result.output.contains("capture again"))
                    assertFalse(ran)
                }
            }
        }

        test("mandatory approvals ignore full tolerance and trust rules", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = object : Tool {
                        override val identity = kinuvo.protocol.plugin.ToolIdentity(kinuvo.protocol.plugin.PluginInstanceId("test.tools"), "private")
                        override val descriptor = toolSpec("private", "fake")
                        override fun assess(args: JsonObject) = kinuvo.server.plugin.Assessment(listOf(
                            kinuvo.server.plugin.Action(Risk.High, listOf("private"), alwaysAsk = true)))
                        override suspend fun execute(args: JsonObject) = "ran"
                    }
                    home.trustRules.update(base.id) { it.copy(trusted = listOf(tool.identity.key)) }
                    for (mode in Tolerance.ids) assertTrue(assertIs<Verdict.Ask>(policy(agent(mode)).decide(tool)).trustKeys.isEmpty())
                }
            }
        }

        test("unknown risk tolerances are rejected") {
            with(it) {
                for (value in listOf("ask", "auto", "unknown")) {
                    kotlin.test.assertFailsWith<IllegalArgumentException> { Tolerance.of(value) }
                }
            }
        }

        test("computer actions are trusted per app never for the whole tool", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val act = object : Tool {
                        override val identity get() = kinuvo.protocol.plugin.ToolIdentity(kinuvo.protocol.plugin.PluginInstanceId("test.tools"), descriptor.name)
                    override val descriptor = toolSpec(kinuvo.protocol.tool.ToolNames.COMPUTER_ACT, "fake")
                        override val kind = kinuvo.server.plugin.ToolKind.ComputerAction
                        override fun assess(args: JsonObject) = kinuvo.server.plugin.Assessment(listOf(kinuvo.server.plugin.Action(
                            Risk.High, listOf(descriptor.name, args.string("app")!!), exact = true)))
                        override suspend fun execute(args: JsonObject) = "ran"
                    }
                    val policy = policy(agent("relaxed"))
                    val chrome = """{"app":"com.android.chrome"}"""
                    val ask = assertIs<Verdict.Ask>(policy.decide(act, chrome))
                    assertEquals(listOf("${act.identity.key} com.android.chrome"), ask.trustKeys)
                    home.trustRules.update(base.id) { it.copy(trusted = it.trusted + act.identity.key) }
                    assertIs<Verdict.Ask>(policy.decide(act, chrome))
                    policy.trust(act, ask.trustKeys)
                    assertEquals(Verdict.Run, policy.decide(act, chrome))
                    assertIs<Verdict.Ask>(policy.decide(act, """{"app":"com.example.bank"}"""))
                }
            }
        }

        test("unsolicited and duplicate responses", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val broker = ApprovalBroker()
                    assertFalse(broker.respond(InteractionId("not-registered"), ApprovalDecision.AllowOnce))
                    val pending = broker.register()
                    assertFalse(broker.respond(InteractionId("not-registered"), ApprovalDecision.AllowOnce))
                    assertTrue(broker.respond(pending.id, ApprovalDecision.Deny("first")))
                    assertFalse(broker.respond(pending.id, ApprovalDecision.AlwaysAllow))
                    assertEquals(ApprovalDecision.Deny("first"), pending.await())
                    pending.close()
                    assertFalse(broker.respond(pending.id, ApprovalDecision.AllowOnce))
                }
            }
        }

        test("concurrent runs with same model id stay independent", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = FakeTool("click", Risk.Medium)
                    val model = scriptedModel { prompt, _ ->
                        val history = prompt.messages
                        if (history.toolResults.isEmpty()) flowOf(StreamFrame.ToolCallComplete("same", "click", "{}"), StreamFrame.End())
                        else flowOf(StreamFrame.TextDelta("done"), StreamFrame.End())
                    }
                    val a = agent()
                    val broker = ApprovalBroker()
                    val runner = AgentRun(a, store, model, listOf(tool), approvals = Approvals(policy(a), broker))
                    val sessions = List(2) { store.createSession(a.id, "").id }
                    val requests = Channel<Pair<SessionId, PendingInteraction.Approval>>(Channel.UNLIMITED)
                    val jobs = sessions.map { id -> launch {
                        runner.run(id, "go").collect { it.approval?.let { approval -> requests.send(id to approval) } }
                    } }
                    val (firstSession, first) = requests.receive()
                    val (secondSession, second) = requests.receive()
                    assertEquals("same", store.entries(a.id, firstSession).filterIsInstance<SessionEntry.ToolCall>().single().id.value)
                    assertEquals("same", store.entries(a.id, secondSession).filterIsInstance<SessionEntry.ToolCall>().single().id.value)
                    assertTrue(first.id != second.id)
                    assertFalse(broker.respond(InteractionId("same"), ApprovalDecision.AllowOnce))
                    assertTrue(broker.respond(first.id, ApprovalDecision.Deny()))
                    assertTrue(broker.respond(second.id, ApprovalDecision.AllowOnce))
                    jobs.forEach { it.join() }
                    assertTrue(store.entries(a.id, firstSession).filterIsInstance<SessionEntry.ToolResult>().single().isError)
                    assertFalse(store.entries(a.id, secondSession).filterIsInstance<SessionEntry.ToolResult>().single().isError)
                    assertEquals(1, tool.calls)
                }
            }
        }

        test("server deny rules win over an agents trust", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val risky = FakeTool("cua__click", Risk.Medium)
                    val policy = policy(agent())
                    policy.trust(risky, listOf("cua__click"))
                    assertFalse(policy.asks(risky))
                    home.trustRules.updateServer { it.copy(deny = kinuvo.protocol.approval.DenyRules(tools = listOf("cua__click"))) }
                    assertIs<Verdict.Block>(policy.decide(risky))
                    assertTrue("cua__click" in home.files.serverConfig.readText())
                }
            }
        }

        test("tolerance and trust rules", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val risky = FakeTool("cua__click", Risk.Medium)
                    val safe = FakeTool("cua__screenshot", Risk.Low)
                    val high = FakeTool("skill_manage", Risk.High)
                    val policy = policy(agent())
                    assertTrue(policy.asks(risky))
                    assertFalse(policy.asks(safe))

                    policy.trust(risky, listOf("cua__click"))
                    policy.trust(risky, listOf("cua__click"))
                    assertFalse(policy.asks(risky))
                    assertEquals(TrustRules(listOf(risky.identity.key)), policy.rules())
                    assertTrue("cua__click" in home.files.config(base.id).readText())

                    assertTrue(policy(agent("strict")).asks(safe))
                    assertFalse(policy(agent("relaxed")).asks(FakeTool("x", Risk.Medium)))
                    assertTrue(policy(agent("relaxed")).asks(high))
                    assertFalse(policy(agent("full")).asks(high))
                }
            }
        }

        test("literal shell commands follow tolerance and Deny rules") {
            with(it) {
                val shell = FakeShell()
                val full = policy(agent("full"))
                fun cmd(command: String) = buildJsonObject { put("command", command) }.toString()
                for (deny in listOf(emptyList(), listOf("git push *"))) {
                    home.trustRules.update(base.id) { r -> r.copy(deny = DenyRules(shell = deny)) }
                    for (line in listOf("cargo build", "npm test", "jq .", "true", "date", "unknown-program argument",
                        "python3 script.py", "./gradlew test", "bash script.sh", "> output")) {
                        assertIs<Verdict.Run>(full.decide(shell, cmd(line)), line)
                    }
                }
                home.trustRules.update(base.id) { r -> r.copy(deny = DenyRules(shell = listOf("cargo *"))) }
                assertIs<Verdict.Block>(full.decide(shell, cmd("cargo build")))
                assertIs<Verdict.Ask>(policy(agent()).decide(shell, cmd("npm test")))
            }
        }

        test("trusted high commands still ask for redirects", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val shell = FakeShell()
                    fun cmd(c: String) = JsonObject(mapOf("command" to kotlinx.serialization.json.JsonPrimitive(c))).toString()
                    val policy = policy(agent())
                    val ask = assertIs<Verdict.Ask>(policy.decide(shell, cmd("rm -rf 'a b'")))
                    policy.trust(shell, ask.trustKeys)
                    assertIs<Verdict.Run>(policy.decide(shell, cmd("rm -rf 'a b'")))
                    assertIs<Verdict.Ask>(policy.decide(shell, cmd("rm -rf a b")))
                    assertEquals(emptyList(), assertIs<Verdict.Ask>(policy.decide(shell, cmd("rm -rf 'a b' > x"))).trustKeys)
                    assertIs<Verdict.Run>(policy(agent("relaxed")).decide(shell, cmd("rm -rf 'a b' > x")))
                }
            }
        }

        test("session trust stays in its session", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val risky = FakeTool("cua__click", Risk.Medium)
                    val trust = SessionTrust()
                    val policy = ApprovalPolicy(agent(), home.trustRules, session = trust.scope(SessionId("s1")))
                    assertTrue(policy.trustForSession(risky, listOf("cua__click")))
                    assertFalse(policy.asks(risky))
                    assertTrue(ApprovalPolicy(agent(), home.trustRules, session = trust.scope(SessionId("s2"))).asks(risky))
                    assertEquals(TrustRules(), policy.rules())
                    assertFalse(policy(agent()).trustForSession(risky, listOf("cua__click")))
                }
            }
        }

        test("deny rules win over everything", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    home.trustRules.update(base.id) { it.copy(trusted = listOf("cua__click"), deny = DenyRules(tools = listOf(FakeTool("cua__click", Risk.Low).identity.key))) }
                    assertIs<Verdict.Block>(policy(agent("full")).decide(FakeTool("cua__click", Risk.Low)))
                    assertIs<Verdict.Run>(policy(agent("full")).decide(FakeTool("other", Risk.High)))
                }
            }
        }

        test("allow once runs and asks again next time", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = FakeTool("cua__click", Risk.Medium)
                    val first = turn(tool, ApprovalDecision.AllowOnce)
                    assertTrue(first.any { it is AgentEvent.InteractionResolved && it.allowed == true })
                    assertEquals(1, tool.calls)
                    assertTrue(turn(tool, ApprovalDecision.AllowOnce).any { it.approval != null })
                    assertEquals(2, tool.calls)
                }
            }
        }

        test("always allow stops asking", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = FakeTool("cua__click", Risk.Medium)
                    turn(tool, ApprovalDecision.AlwaysAllow)
                    val second = turn(tool, ApprovalDecision.Deny("should not be asked"))
                    assertTrue(second.none { it.approval != null })
                    assertEquals(2, tool.calls)
                }
            }
        }

        test("deny returns note to model", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = FakeTool("cua__click", Risk.Medium)
                    turn(tool, ApprovalDecision.Deny("not now"))
                    assertEquals(0, tool.calls)
                    val result = lastEntries.filterIsInstance<SessionEntry.ToolResult>().single()
                    assertTrue(result.isError)
                    assertEquals("The user denied this call. Note: not now", result.output)
                    assertIs<SessionEntry.AssistantMessage>(lastEntries.filterNot { it is SessionEntry.Measurement }.last())
                }
            }
        }

        test("stop while waiting records denial", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = FakeTool("cua__click", Risk.Medium)
                    turn(tool, null)
                    assertEquals(0, tool.calls)
                    assertEquals("Denied (stopped)", lastEntries.filterIsInstance<SessionEntry.ToolResult>().single().output)
                }
            }
        }

        test("auto risk tools never ask", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tool = FakeTool("memory", Risk.Low)
                    assertTrue(turn(tool, ApprovalDecision.Deny()).none { it.approval != null })
                    assertEquals(1, tool.calls)
                }
            }
        }
    }
}
