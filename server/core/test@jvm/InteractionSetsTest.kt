package kinuvo.server

import kinuvo.protocol.execution.ExecutionOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.coroutineContext

import arrow.core.raise.context.either
import kinuvo.harness.Agent
import kinuvo.protocol.Api
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.session.*
import kinuvo.protocol.team.TeamError
import kinuvo.protocol.team.TeamOperations
import kinuvo.protocol.team.TeamRespondParams
import kinuvo.protocol.team.TeamSendParams
import kinuvo.protocol.team.TeamSpec
import kinuvo.testing.server.FakeHarness
import kinuvo.testing.server.FakeTool
import kinuvo.testing.server.FakeTools
import kinuvo.testing.server.TestServer
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonNull
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.*
import kotlin.time.Duration.Companion.milliseconds

private class InteractionSetsTestFixture {
    val form = InteractionAnswer.Questions(mapOf("ok" to listOf("yes")))
    val hold = """{"questions":[{"id":"ok","label":"Wait","kind":"text"}]}"""

    suspend fun untilReady(condition: suspend () -> Boolean) = withTimeout(5_000) { while (!condition()) delay(10) }

    suspend fun TestServer.extra(agent: Agent, session: SessionId): Broker<Map<String, List<String>>?>.Pending {
        val pending = harness.questions.register()
        harness.log.publish(agent.id, session, AgentEvent.InteractionRequested(PendingInteraction.Questions(pending.id, ToolCallId("extra-${pending.id.value}"), "Extra", emptyList())))
        return pending
    }

    suspend fun TestServer.live(agent: Agent, session: SessionId): LiveState {
        var state = LiveState()
        val subscriber = SessionLog.Subscriber { update -> (update.change as? SessionChange.Snapshot)?.let { state = it.snapshot.state }; true }
        harness.log.subscribe(agent.id, session, null, 100, subscriber)
        harness.log.unsubscribe(session, subscriber)
        return state
    }

    suspend fun TestServer.replies(agent: Agent, session: SessionId) =
        harness.store.entries(agent.id, session).filterIsInstance<SessionEntry.AssistantMessage>().map { it.text }

    fun parallelRequests() = FakeHarness("fake") { _ ->
        coroutineScope {
            launch { askQuestions("A", Question("q", "A")) }
            launch { askQuestions("B", Question("q", "B")) }
        }
        reply("both answered")
    }
}

val InteractionSetsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { InteractionSetsTestFixture() } asContextForEach {
        test("a single answer resumes a parked approval in a continuation run") {
            with(it) {
                lateinit var agent: Agent
                val deploy = FakeTool("deploy", Risk.High) { "deployed" }
                TestServer.start(plugins = listOf(FakeTools(deploy)), script = {
                    on("deploy") { toolCall("deploy"); reply("done") }
                }, scenario = { agent = agent("work") }).use { server ->
                    val session = server.startSession(agent.id)
                    val events = CopyOnWriteArrayList<AgUiEvent>()
                    server.harness.log.subscribe(agent.id, session.id, null, 100, SessionLog.Subscriber { update ->
                        (update.change as? SessionChange.Run)?.let { events += it.event }
                        true
                    })
                    val client = server.client().also { it.connect() }
                    client.call(ChatOperations.Send, SendParams(agent.id, session.id, "deploy"))
                    untilReady { events.lastOrNull() is AgUiEvent.RunFinished }
                    val parked = assertIs<AgUiEvent.RunFinished>(events.last())
                    val interrupt = assertIs<RunOutcome.Interrupted>(parked.outcome).interrupts.single()
                    val approval = server.harness.log.pending(session.id).single()
                    assertEquals(approval.id.value, interrupt.id)
                    assertTrue(server.harness.approvals.waiting(approval.id))
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                    untilReady { (events.lastOrNull() as? AgUiEvent.RunFinished)?.outcome is RunOutcome.Success }
                    assertEquals(listOf(parked.runId, "${parked.runId}~1"), events.filterIsInstance<AgUiEvent.RunStarted>().map { it.runId })
                    assertEquals("deployed", events.filterIsInstance<AgUiEvent.ToolCallResult>().single().content)
                    assertTrue(server.harness.log.pending(session.id).isEmpty())
                    assertFalse(client.call(SessionOperations.Respond, RespondParams(session.id, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                }
            }
        }

        test("an answer waits for every open interaction of the run") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("hold") { toolCall("ask_user", hold); reply("parent done") } }, scenario = { agent = agent("work") { it.copy(approvals = "full") } }).use { server ->
                    val session = server.startSession(agent.id, "hold")
                    untilReady { server.harness.log.pending(session.id).isNotEmpty() }
                    val first = server.extra(agent, session.id)
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    val ask = server.harness.log.pending(session.id).first { it.id != first.id }
                    suspend fun respond(id: InteractionId) = client.call(SessionOperations.Respond, RespondParams(session.id, id, form))

                    assertTrue(respond(ask.id))
                    delay(300)
                    assertEquals(2, server.harness.log.pending(session.id).size)
                    assertEquals(setOf(ask.id), server.live(agent, session.id).staged)
                    assertFalse(server.replies(agent, session.id).contains("parent done"))
                    assertFalse(respond(ask.id), "a duplicate answer is refused")

                    val late = server.extra(agent, session.id)
                    assertTrue(respond(first.id))
                    delay(300)
                    assertFalse(server.replies(agent, session.id).contains("parent done"), "a sibling raised before release joins the set")
                    assertTrue(respond(late.id))
                    untilReady { server.replies(agent, session.id).contains("parent done") }
                    assertEquals(mapOf("ok" to listOf("yes")), first.await())
                    assertEquals(mapOf("ok" to listOf("yes")), late.await())
                    assertFalse(respond(first.id), "a late answer is refused")
                }
            }
        }

        test("an answer of the wrong kind is refused and the interaction stays answerable") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("hold") { toolCall("ask_user", hold); reply("parent done") } }, scenario = { agent = agent("work") { it.copy(approvals = "full") } }).use { server ->
                    val session = server.startSession(agent.id, "hold")
                    untilReady { server.harness.log.pending(session.id).isNotEmpty() }
                    val ask = server.harness.log.pending(session.id).single()
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    assertFails { client.call(SessionOperations.Respond, RespondParams(session.id, ask.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))) }
                    assertFails { client.call(SessionOperations.Respond, RespondParams(session.id, ask.id, InteractionAnswer.Harness(JsonNull))) }
                    assertTrue(server.live(agent, session.id).staged.isEmpty())
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, ask.id, form)))
                    untilReady { server.replies(agent, session.id).contains("parent done") }
                }
            }
        }

        test("a cancelled responder cannot interrupt a claimed release") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("regular") { reply("ok") } }, scenario = { agent = agent("work") }).use { server ->
                    val session = server.startSession(agent.id)
                    val first = server.extra(agent, session.id)
                    val second = server.extra(agent, session.id)
                    val sets = server.harness.interactions
                    fun answer(id: InteractionId) = RespondParams(session.id, id, form)
                    val released = mutableListOf<InteractionId>()
                    assertTrue(sets.respond(answer(second.id), true) { released += it.requestId; true })
                    val hanging = CompletableDeferred<Boolean>()
                    val entered = CompletableDeferred<Unit>()
                    val responder = launch(Dispatchers.Default) { sets.respond(answer(first.id), true) { entered.complete(Unit); hanging.await() } }
                    withTimeout(5_000) { entered.await() }
                    responder.cancelAndJoin()
                    hanging.complete(true)
                    untilReady { released.contains(second.id) }
                    assertFalse(sets.respond(answer(first.id), true) { true }, "the claim stays with the release")
                }
            }
        }

        test("a release that returns false unstages the interaction so it can be answered again") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("regular") { reply("ok") } }, scenario = { agent = agent("work") }).use { server ->
                    val session = server.startSession(agent.id)
                    val only = server.extra(agent, session.id)
                    val sets = server.harness.interactions
                    val answer = RespondParams(session.id, only.id, form)
                    val unstaged = CompletableDeferred<Unit>()
                    val device = SessionLog.Subscriber { update ->
                        if ((update.change as? SessionChange.Item)?.event == AgentEvent.InteractionUnstaged(only.id)) unstaged.complete(Unit)
                        true
                    }
                    server.harness.log.subscribe(agent.id, session.id, null, 100, device)
                    assertFalse(sets.respond(answer, true) { false })
                    withTimeout(5_000) { unstaged.await() }
                    assertTrue(server.live(agent, session.id).staged.isEmpty())
                    assertTrue(sets.respond(answer, true) { true })
                }
            }
        }

        test("a responder cancelled while staging still releases the answer") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("regular") { reply("ok") } }, scenario = { agent = agent("work") }).use { server ->
                    val session = server.startSession(agent.id)
                    val only = server.extra(agent, session.id)
                    val sets = server.harness.interactions
                    val staging = CompletableDeferred<Unit>()
                    val releaseStaging = java.util.concurrent.CountDownLatch(1)
                    server.harness.log.subscribe(agent.id, session.id, null, 100, SessionLog.Subscriber { update ->
                        if ((update.change as? SessionChange.Item)?.event == AgentEvent.InteractionStaged(only.id)) { staging.complete(Unit); check(releaseStaging.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
                        true
                    })
                    val released = CompletableDeferred<InteractionId>()
                    val responder = launch(Dispatchers.Default) { sets.respond(RespondParams(session.id, only.id, form), true) { released.complete(it.requestId); true } }
                    try {
                        withTimeout(5_000) { staging.await() }
                        responder.cancel()
                    } finally { releaseStaging.countDown() }
                    responder.join()
                    assertEquals(only.id, withTimeout(5_000) { released.await() })
                }
            }
        }

        test("an answer after stop cannot release the run") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("regular") { reply("ok") } }, scenario = { agent = agent("work") }).use { server ->
                    val session = server.startSession(agent.id)
                    val first = server.extra(agent, session.id)
                    val second = server.extra(agent, session.id)
                    val sets = server.harness.interactions
                    fun answer(id: InteractionId) = RespondParams(session.id, id, form)
                    val released = mutableListOf<InteractionId>()
                    assertTrue(sets.respond(answer(first.id), true) { released += it.requestId; true })
                    sets.stop(session.id)
                    assertFalse(sets.respond(answer(second.id), true) { released += it.requestId; true })
                    assertFalse(sets.respond(answer(first.id), true) { released += it.requestId; true })
                    assertTrue(released.isEmpty())
                    val later = server.extra(agent, session.id)
                    assertTrue(sets.respond(answer(later.id), true) { released += it.requestId; true })
                    assertTrue(released.isEmpty(), "stopped siblings still block the set")
                }
            }
        }

        test("stop without a run leaves an out of run interaction answerable") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("regular") { reply("ok") } }, scenario = { agent = agent("work") }).use { server ->
                    val session = server.startSession(agent.id)
                    val open = server.extra(agent, session.id)
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    client.call(ChatOperations.Stop, StopParams(session.id))
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, open.id, form)))
                    assertEquals(mapOf("ok" to listOf("yes")), open.await())
                }
            }
        }

        test("a resolution published under the released works lock does not deadlock") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("regular") { reply("ok") } }, scenario = { agent = agent("work") }).use { server ->
                    val session = server.startSession(agent.id)
                    val first = server.extra(agent, session.id)
                    val second = server.extra(agent, session.id)
                    val work = Mutex()
                    val released = CompletableDeferred<Unit>()
                    assertTrue(server.harness.interactions.respond(RespondParams(session.id, first.id, form), true) { work.withLock { released.complete(Unit) }; true })
                    withTimeout(5_000) { work.withLock { server.harness.log.publish(agent.id, session.id, AgentEvent.InteractionResolved(second.id)) } }
                    withTimeout(5_000) { released.await() }
                }
            }
        }

        test("a stop after the answer was claimed still ends cleanly") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("regular") { reply("ok") } }, scenario = { agent = agent("work") }).use { server ->
                    val session = server.startSession(agent.id)
                    val only = server.extra(agent, session.id)
                    val sets = server.harness.interactions
                    val hanging = CompletableDeferred<Boolean>()
                    val responder = async(Dispatchers.Default) { sets.respond(RespondParams(session.id, only.id, form), true) { hanging.await() } }
                    delay(200)
                    sets.stop(session.id)
                    hanging.complete(true)
                    assertTrue(responder.await())
                }
            }
        }

        test("an answer staged for an interaction keeps its timeout from settling it") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("hold") { toolCall("ask_user", hold); reply("parent done") } }, scenario = { agent = agent("work") { it.copy(approvals = "full") } }).use { server ->
                    val session = server.startSession(agent.id, "hold")
                    untilReady { server.harness.log.pending(session.id).isNotEmpty() }
                    val ask = server.harness.log.pending(session.id).single()
                    val extra = server.extra(agent, session.id)
                    val waiting = async(Dispatchers.Default) { extra.await(50.milliseconds) }
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, extra.id, form)))
                    delay(300)
                    assertFalse(waiting.isCompleted, "the staged answer outlives the timeout")
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, ask.id, form)))
                    assertEquals(mapOf("ok" to listOf("yes")), waiting.await())
                }
            }
        }

        test("a timeout racing an answer settles exactly once", testConfig = TestConfig.coroutineContext(Dispatchers.Default)) {
            with(it) {
                repeat(300) {
                    val broker = Broker<ApprovalDecision>()
                    val pending = broker.register()
                    val waiting = async { pending.await(1.milliseconds) }
                    val answered = async { broker.respond(pending.id, ApprovalDecision.AllowOnce) }
                    assertEquals(answered.await(), waiting.await() != null)
                    assertFalse(broker.respond(pending.id, ApprovalDecision.AllowOnce))
                }
            }
        }

        test("a queued message waits for the open interaction") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("hold") { toolCall("ask_user", hold); reply("parent done") } }, scenario = { agent = agent("work") { it.copy(approvals = "full") } }).use { server ->
                    val session = server.startSession(agent.id, "hold")
                    untilReady { server.harness.log.pending(session.id).isNotEmpty() }
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    client.call(ChatOperations.Send, SendParams(agent.id, session.id, "second"))
                    delay(300)
                    assertEquals(listOf("second"), server.live(agent, session.id).queued.map { it.text })
                    val ask = server.harness.log.pending(session.id).single()
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, ask.id, form)))
                    untilReady { server.harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.UserMessage>().size == 2 }
                    assertEquals(listOf("hold", "second"), server.harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.UserMessage>().map { it.text })
                }
            }
        }

        test("a sub agent wake waits for the open interaction of an idle session") {
            with(it) {
                lateinit var agent: Agent
                TestServer.start(script = { on("regular") { reply("regular answer") } }, scenario = { agent = agent("work") { it.copy(approvals = "full") } }).use { server ->
                    val parent = server.startSession(agent.id)
                    val open = server.extra(agent, parent.id)
                    val children = server.harness.subAgents!!
                    either { children.spawn(agent.id, parent.id, ToolCallId("regular"), agent.id, "regular") }.getOrNull() ?: error("spawn failed")
                    untilReady { children.list(agent.id, parent.id).values.all { it.status == SubAgentStatus.Completed } }
                    delay(300)
                    fun reports() = runBlocking { server.harness.store.entries(agent.id, parent.id).filterIsInstance<SessionEntry.ToolReport>() }
                    assertTrue(reports().isEmpty())
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(parent.id, open.id, form)))
                    open.await()
                    open.close()
                    server.harness.log.publish(agent.id, parent.id, AgentEvent.InteractionResolved(open.id))
                    untilReady { reports().isNotEmpty() }
                }
            }
        }

        test("teams and sessions answer through the same set") {
            with(it) {
                lateinit var first: Agent
                TestServer.start(script = { on("hold") { toolCall("ask_user", hold); reply("first done") } }, scenario = {
                    first = agent("first") { it.copy(approvals = "full") }; agent("second")
                }).use { server ->
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    val team = client.call(TeamOperations.Create, TeamSpec("Work", listOf(AgentId("first"), AgentId("second")))).team
                    client.call(TeamOperations.Send, TeamSendParams(team.id, "hold"))
                    val member = team.members.first().sessionId
                    untilReady { server.harness.log.pending(member).isNotEmpty() }
                    val ask = server.harness.log.pending(member).single()
                    val extra = server.extra(first, member)
                    untilReady { throwing<TeamError, _> { server.harness.teams!!.get(team.id) }.pending.any { it.interaction.id == ask.id } }
                    assertTrue(client.call(TeamOperations.Respond, TeamRespondParams(team.id, ask.id, form)))
                    assertEquals(setOf(ask.id), server.live(first, member).staged)
                    assertFalse(server.replies(first, member).contains("first done"))
                    assertFalse(client.call(TeamOperations.Respond, TeamRespondParams(team.id, ask.id, form)))
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(member, extra.id, form)))
                    untilReady { server.replies(first, member).contains("first done") }
                }
            }
        }

        test("parallel external requests release together and stop cancels them") {
            with(it) {
                val harness = parallelRequests()
                TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") }).use { server ->
                    val session = server.startSession(AgentId("ext"), "Start")
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    suspend fun snapshot() = client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value))
                    untilReady { snapshot().pending.size == 2 }
                    val (a, b) = snapshot().pending.map { it.id }
                    val answer = InteractionAnswer.Questions(emptyMap())
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, a, answer)))
                    delay(300)
                    assertEquals(2, snapshot().pending.size)
                    assertFalse(client.call(SessionOperations.Respond, RespondParams(session.id, a, answer)), "duplicate")
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, b, answer)))
                    untilReady { snapshot().phase == ExecutionPhase.Idle }
                    assertTrue(snapshot().pending.isEmpty())

                    client.call(ChatOperations.Send, SendParams(AgentId("ext"), session.id, "again"))
                    untilReady { snapshot().pending.size == 2 }
                    val (c, d) = snapshot().pending.map { it.id }
                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, c, answer)))
                    client.call(ChatOperations.Stop, StopParams(session.id))
                    untilReady { snapshot().pending.isEmpty() }
                    assertFalse(client.call(SessionOperations.Respond, RespondParams(session.id, d, answer)), "after stop d")
                    assertFalse(client.call(SessionOperations.Respond, RespondParams(session.id, c, answer)), "after stop c")
                }
            }
        }

        test("a lost external request cannot be answered") {
            with(it) {
                val harness = parallelRequests()
                TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") }).use { server ->
                    val session = server.startSession(AgentId("ext"), "Start")
                    val client = server.client(token = server.auth.sessionToken()); client.connect()
                    suspend fun snapshot() = client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value))
                    untilReady { snapshot().pending.size == 2 }
                    val ids = snapshot().pending.map { it.id }
                    client.call(ExecutionOperations.Close, ExecutionRef(session.id.value))
                    assertEquals(ExecutionPhase.Lost, snapshot().phase)
                    assertTrue(snapshot().pending.isEmpty())
                    ids.forEach { assertFalse(client.call(SessionOperations.Respond, RespondParams(session.id, it, InteractionAnswer.Questions(emptyMap())))) }
                }
            }
        }
    }
}
