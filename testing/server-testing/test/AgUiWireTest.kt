package kinuvo.testing.server

import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import com.networknt.schema.InputFormat
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import kinuvo.client.KinuvoClient
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.approval.approval
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionParams
import kinuvo.protocol.session.SessionSnapshot
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.session.StopParams
import kinuvo.protocol.session.SubscribeParams
import kinuvo.testing.harness.awaitCondition
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The Session subscription of a real Server run: AG-UI 1.0 events inside a Kinuvo envelope. */
private class AgUiWireTestFixture {
    val deploy = FakeTool("deploy", Risk.High, reason = "Pushes to production") { "deployed" }
    val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        .getSchema(requireNotNull(javaClass.getResourceAsStream("/agui/schema.json")).readBytes().decodeToString())

    fun conform(events: List<AgUiEvent>) {
        var running = false
        val open = mutableSetOf<String>()
        events.forEach { event ->
            val json = ProtocolJson.encodeToString(AgUiEvent.serializer(), event)
            val errors = schema.validate(json, InputFormat.JSON)
            assertTrue(errors.isEmpty(), "$json\n${errors.joinToString("\n")}")
            when (event) {
                is AgUiEvent.RunStarted -> { assertTrue(!running, "RUN_STARTED inside a run"); running = true }
                is AgUiEvent.RunFinished, is AgUiEvent.RunError -> { assertTrue(running, "terminal outside a run"); assertTrue(open.isEmpty(), "open items $open"); running = false }
                is AgUiEvent.TextMessageStart -> { assertTrue(running); open += "text:${event.messageId}" }
                is AgUiEvent.TextMessageEnd -> assertTrue(open.remove("text:${event.messageId}"))
                is AgUiEvent.ReasoningMessageStart -> { assertTrue(running); open += "reasoning:${event.messageId}" }
                is AgUiEvent.ReasoningMessageEnd -> assertTrue(open.remove("reasoning:${event.messageId}"))
                is AgUiEvent.ToolCallStart -> { assertTrue(running); open += "tool:${event.toolCallId}" }
                is AgUiEvent.ToolCallEnd -> assertTrue(open.remove("tool:${event.toolCallId}"))
                else -> assertTrue(running, "$event outside a run")
            }
        }
        assertTrue(!running, "the stream ended inside a run")
    }

    suspend fun runUntilApproval(client: KinuvoClient, session: SessionInfo) = coroutineScope {
        val approval = async(start = CoroutineStart.UNDISPATCHED) { client.events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Item)?.event?.approval }.first() }
        client.call(ChatOperations.Send, SendParams(AgentId("work"), session.id, "please deploy"))
        approval.await()
    }

    suspend fun snapshotOf(client: KinuvoClient, session: SessionInfo): SessionSnapshot = coroutineScope {
        val snapshot = async(start = CoroutineStart.UNDISPATCHED) {
            client.events(SessionOperations.Updates).filter { it.sessionId == session.id }.mapNotNull { (it.change as? SessionChange.Snapshot)?.snapshot }.first()
        }
        client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("work"), session.id))
        snapshot.await()
    }
}

val AgUiWireTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AgUiWireTestFixture() } asContextForEach {
        test("a real run streams an interrupt then a new run and every event conforms") {
            with(it) {
                lateinit var session: SessionInfo
                val server = TestServer.start(
                    plugins = listOf(FakeTools(deploy)),
                    script = { on("please deploy") { toolCall("deploy"); reply("Done") } },
                    scenario = { session = session(agent("work")) },
                )
                server.use {
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        val changes = mutableListOf<SessionChange>()
                        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events(SessionOperations.Updates).filter { it.sessionId == session.id }.collect { synchronized(changes) { changes += it.change } } }
                        client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("work"), session.id))
                        val approval = runUntilApproval(client, session)
                        awaitCondition("the run to park", 5.seconds) { synchronized(changes) { changes.any { (it as? SessionChange.Run)?.event is AgUiEvent.RunFinished } } }

                        val reconnected = server.client("phone", server.pairDevice("phone")).also { it.connect() }
                        val snapshot = snapshotOf(reconnected, session)
                        assertEquals(synchronized(changes) { changes.filterIsInstance<SessionChange.Run>().map { it.event } }, snapshot.run.map { it.event })
                        assertEquals(approval.id.value, assertIs<RunOutcome.Interrupted>(assertIs<AgUiEvent.RunFinished>(snapshot.run.last().event).outcome).interrupts.single().id)
                        assertEquals(listOf(approval.id), snapshot.state.pending.map { it.id })

                        assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                        awaitCondition("the final wire event", 5.seconds) { synchronized(changes) { changes.any { ((it as? SessionChange.Run)?.event as? AgUiEvent.RunFinished)?.outcome is RunOutcome.Success } } }
                        collector.cancelAndJoin()
                        val run = synchronized(changes) { changes.filterIsInstance<SessionChange.Run>().map { it.event } }
                        conform(run)
                        val started = run.filterIsInstance<AgUiEvent.RunStarted>().map { it.runId }
                        assertEquals(listOf(started[0], "${started[0]}~1"), started)
                        val interrupted = assertIs<RunOutcome.Interrupted>(run.filterIsInstance<AgUiEvent.RunFinished>().first().outcome)
                        assertEquals(approval.id.value, interrupted.interrupts.single().id)
                        assertEquals(approval.toolCallId.value, interrupted.interrupts.single().toolCallId)
                        assertEquals(RunOutcome.Success(), run.filterIsInstance<AgUiEvent.RunFinished>().last().outcome)
                        assertTrue(run.indexOfFirst { it is AgUiEvent.ToolCallResult } > run.indexOfLast { it is AgUiEvent.RunStarted })
                        assertTrue(run.filterIsInstance<AgUiEvent.TextMessageContent>().any { it.delta.contains("Done") })
                        reconnected.close()
                    }
                }
            }
        }

        test("an approval inside a script interrupts the run") {
            with(it) {
                lateinit var session: SessionInfo
                val server = TestServer.start(
                    plugins = listOf(FakeTools(deploy, FakeConnect("link"), FakeScript("script", "deploy", "link"))),
                    script = { on("please script") { toolCall("script"); reply("Done") } },
                    scenario = { session = session(agent("work")) },
                )
                server.use {
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        val changes = mutableListOf<SessionChange>()
                        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events(SessionOperations.Updates).filter { it.sessionId == session.id }.collect { synchronized(changes) { changes += it.change } } }
                        client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("work"), session.id))
                        val approval = coroutineScope {
                            val asked = async(start = CoroutineStart.UNDISPATCHED) { client.events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Item)?.event?.approval }.first() }
                            client.call(ChatOperations.Send, SendParams(AgentId("work"), session.id, "please script"))
                            asked.await()
                        }
                        awaitCondition("the run to park", 5.seconds) { synchronized(changes) { changes.any { (it as? SessionChange.Run)?.event is AgUiEvent.RunFinished } } }
                        assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                        fun finished() = synchronized(changes) { changes.filterIsInstance<SessionChange.Run>().map { it.event }.filterIsInstance<AgUiEvent.RunFinished>() }
                        awaitCondition("the run to park on the sign-in", 5.seconds) { finished().size == 2 }
                        val connect = assertIs<RunOutcome.Interrupted>(finished().last().outcome).interrupts.single()
                        assertEquals("kinuvo:connect", connect.reason)
                        assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, InteractionId(connect.id), InteractionAnswer.Connect(true))))
                        awaitCondition("the final wire event", 5.seconds) { synchronized(changes) { changes.any { ((it as? SessionChange.Run)?.event as? AgUiEvent.RunFinished)?.outcome is RunOutcome.Success } } }
                        collector.cancelAndJoin()
                        val run = synchronized(changes) { changes.filterIsInstance<SessionChange.Run>().map { it.event } }
                        conform(run)
                        val interrupted = assertIs<RunOutcome.Interrupted>(run.filterIsInstance<AgUiEvent.RunFinished>().first().outcome)
                        assertEquals(approval.id.value, interrupted.interrupts.single().id)
                        assertEquals(RunOutcome.Success(), run.filterIsInstance<AgUiEvent.RunFinished>().last().outcome)
                    }
                }
            }
        }

        test("stop on a parked run ends with items and no new run") {
            with(it) {
                lateinit var session: SessionInfo
                val server = TestServer.start(
                    plugins = listOf(FakeTools(deploy)),
                    script = { on("please deploy") { toolCall("deploy"); reply("Done") } },
                    scenario = { session = session(agent("work")) },
                )
                server.use {
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        val changes = mutableListOf<SessionChange>()
                        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events(SessionOperations.Updates).filter { it.sessionId == session.id }.collect { synchronized(changes) { changes += it.change } } }
                        client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("work"), session.id))
                        val approval = runUntilApproval(client, session)
                        awaitCondition("the run to park", 5.seconds) { synchronized(changes) { changes.any { (it as? SessionChange.Run)?.event is AgUiEvent.RunFinished } } }
                        val parkedAt = synchronized(changes) { changes.size }
                        client.call(ChatOperations.Stop, StopParams(session.id))
                        awaitCondition("Idle", 5.seconds) { synchronized(changes) { changes.drop(parkedAt).any { (it as? SessionChange.Item)?.event == AgentEvent.Idle } } }
                        collector.cancelAndJoin()
                        val after = synchronized(changes) { changes.drop(parkedAt) }
                        assertTrue(after.none { it is SessionChange.Run }, "$after")
                        assertTrue(after.any { ((it as? SessionChange.Item)?.event as? AgentEvent.InteractionResolved)?.id == approval.id }, "$after")
                        assertEquals(SessionStatus.Idle, client.call(SessionOperations.Get, SessionParams(AgentId("work"), session.id)).status)
                        conform(synchronized(changes) { changes.filterIsInstance<SessionChange.Run>().map { it.event } })
                    }
                }
            }
        }

        test("stop on an active run ends it cancelled") {
            with(it) {
                lateinit var session: SessionInfo
                val never = CompletableDeferred<String>()
                val entered = CompletableDeferred<Unit>()
                val server = TestServer.start(
                    plugins = listOf(FakeTools(FakeTool("wait") { entered.complete(Unit); never.await() })),
                    script = { on("hold") { toolCall("wait"); reply("unreachable") } },
                    scenario = { session = session(agent("work")) },
                )
                server.use {
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        val changes = mutableListOf<SessionChange>()
                        val collector = launch(start = CoroutineStart.UNDISPATCHED) { client.events(SessionOperations.Updates).filter { it.sessionId == session.id }.collect { synchronized(changes) { changes += it.change } } }
                        client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("work"), session.id))
                        client.call(ChatOperations.Send, SendParams(AgentId("work"), session.id, "hold"))
                        withTimeout(5.seconds) { entered.await() }
                        client.call(ChatOperations.Stop, StopParams(session.id))
                        awaitCondition("the run to end", 5.seconds) { synchronized(changes) { changes.any { (it as? SessionChange.Run)?.event is AgUiEvent.RunFinished } } }
                        collector.cancelAndJoin()
                        val run = synchronized(changes) { changes.filterIsInstance<SessionChange.Run>().map { it.event } }
                        conform(run)
                        assertEquals(RunOutcome.Cancelled, assertIs<AgUiEvent.RunFinished>(run.last()).outcome)
                    }
                }
            }
        }
    }
}
