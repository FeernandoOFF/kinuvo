@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.gateways.acp

import kinuvo.gateways.acp.KinuvoAgentTestFixture.FakeExecution

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import com.agentclientprotocol.agent.v2.Agent
import com.agentclientprotocol.client.v2.*
import com.agentclientprotocol.model.ElicitationContentValue
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.PROTOCOL_VERSION_V2
import com.agentclientprotocol.model.v2.*
import com.agentclientprotocol.protocol.Protocol
import com.agentclientprotocol.transport.StdioTransport
import kinuvo.harness.ExecutionDispatch
import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import kotlin.test.*
import java.util.concurrent.atomic.AtomicInteger
import com.agentclientprotocol.model.v2.SessionUpdate

private class KinuvoAgentTestFixture {
    val approval = PendingInteraction.HarnessApproval(InteractionId("ask"), "Run", null, listOf(ExternalApprovalOption("allow_once", "Allow once", "allow_once")))

    suspend fun acp(backend: FakeExecution, prompts: AtomicInteger, awaitPoll: suspend () -> Unit = { delay(100) }, block: suspend (Channel<SessionUpdate>) -> Unit) {
        try { acpWithin(backend, prompts, awaitPoll, block) }
        catch (e: TimeoutCancellationException) { throw AssertionError("Timed out at '${backend.step}': ${backend.state}, answered ${backend.answers.map { it.requestId.value }}, stopped ${backend.stopped}", e) }
    }

    private suspend fun acpWithin(backend: FakeExecution, prompts: AtomicInteger, awaitPoll: suspend () -> Unit, block: suspend (Channel<SessionUpdate>) -> Unit) {
        withTimeout(15000) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val toAgent = Channel<String>(Channel.UNLIMITED)
            val toClient = Channel<String>(Channel.UNLIMITED)
            val server = Protocol(scope, StdioTransport(scope, Dispatchers.Default, toAgent.receiveAsFlow(), toClient::send))
            val peer = Protocol(scope, StdioTransport(scope, Dispatchers.Default, toClient.receiveAsFlow(), toAgent::send))
            Agent(server, KinuvoAgent(backend, AgentId("native"), awaitPoll))
            val client = Client(peer, object : ElicitationHandler {
                override suspend fun createElicitation(request: CreateElicitationRequest) = CreateElicitationResponse(ElicitationAction.Decline)
            })
            try {
                server.start(); peer.start()
                client.initialize(ClientInfo(PROTOCOL_VERSION_V2, Implementation("test", "1")))
                val session = client.newSession("/tmp", operations = object : ClientSessionOperations {
                    override suspend fun requestPermission(request: RequestPermissionRequest): RequestPermissionResponse {
                        prompts.incrementAndGet()
                        return RequestPermissionResponse(RequestPermissionOutcome.Selected(request.options.first().optionId))
                    }
                })
                val updates = Channel<SessionUpdate>(Channel.UNLIMITED)
                scope.launch { session.updates.collect { updates.send(it.update) } }
                session.prompt(listOf(ContentBlock.Text("hello")))
                backend.step = "started"
                backend.started.await()
                backend.edit { it.copy(phase = ExecutionPhase.RequiresAction, pending = listOf(approval)) }
                block(updates)
            } finally { server.close(); peer.close(); scope.cancel() }
        }
    }

    class FakeExecution : ExecutionDispatch {
        private val current = java.util.concurrent.atomic.AtomicReference(ExecutionSnapshot(SessionId("s")))
        var state: ExecutionSnapshot
            get() = current.get()
            set(value) = current.set(value)
        fun edit(change: (ExecutionSnapshot) -> ExecutionSnapshot) { current.updateAndGet(change) }
        @Volatile var step = "setup"
        val answers = java.util.concurrent.CopyOnWriteArrayList<RespondParams>()
        val answered = Channel<RespondParams>(Channel.UNLIMITED)
        @Volatile var refuse = 0
        @Volatile var keepPending = false
        @Volatile var staleStage = false
        val stopped = mutableListOf<String>()
        val started = CompletableDeferred<Unit>()
        val approval = CompletableDeferred<Unit>()
        val form = CompletableDeferred<Unit>()
        val link = CompletableDeferred<Unit>()
        val linkRetried = CompletableDeferred<Unit>()
        override suspend fun create(agentId: AgentId) = kinuvo.protocol.session.SessionInfo(SessionId("s"), agentId, "ACP")
        override suspend fun snapshot(agentId: AgentId, sessionId: SessionId) = state
        override suspend fun send(params: SendParams): SendResult { edit { it.copy(phase = ExecutionPhase.Running) }; started.complete(Unit); return SendResult(SessionId("s"), RunId("run"), "accepted") }
        override suspend fun stop(sessionId: SessionId) { stopped.add(sessionId.value); edit { it.copy(phase = ExecutionPhase.Idle) } }
        override suspend fun answer(answer: RespondParams): Boolean {
            answers.add(answer)
            answered.send(answer)
            if (staleStage) {
                if (answer.requestId == InteractionId("ask")) { edit { it.copy(staged = it.staged + answer.requestId) }; throw IllegalArgumentException("already answered") }
                return true
            }
            if (answer.requestId == InteractionId("ask")) {
                if (refuse-- > 0) throw IllegalArgumentException("refused")
                if (keepPending) return true
                edit { it.copy(phase = ExecutionPhase.Running, pending = emptyList()) }; approval.complete(Unit); return true
            }
            if (answer.requestId == InteractionId("link") && answers.count { it.requestId == answer.requestId } == 1) { link.complete(Unit); throw IllegalArgumentException("refused") }
            edit { it.copy(phase = ExecutionPhase.Running, pending = emptyList()) }
            when (answer.requestId) {
                InteractionId("approval") -> approval.complete(Unit)
                InteractionId("link") -> linkRetried.complete(Unit)
                else -> form.complete(Unit)
            }
            return true
        }
    }
}

val KinuvoAgentTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { KinuvoAgentTestFixture() } asContextForEach {
        test("sdk client sees acceptance output actions completion and cancel") {
            with(it) {
                withTimeout(15000) {
                    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                    val toAgent = Channel<String>(Channel.UNLIMITED)
                    val toClient = Channel<String>(Channel.UNLIMITED)
                    val server = Protocol(scope, StdioTransport(scope, Dispatchers.Default, toAgent.receiveAsFlow(), toClient::send))
                    val peer = Protocol(scope, StdioTransport(scope, Dispatchers.Default, toClient.receiveAsFlow(), toAgent::send))
                    val backend = FakeExecution()
                    Agent(server, KinuvoAgent(backend, AgentId("native")))
                    val client = Client(peer, object : ElicitationHandler {
                        override suspend fun createElicitation(request: CreateElicitationRequest): CreateElicitationResponse =
                            CreateElicitationResponse(ElicitationAction.Accept(mapOf("name" to ElicitationContentValue.StringValue("Ada"))))
                    })
                    try {
                        server.start(); peer.start()
                        client.initialize(ClientInfo(PROTOCOL_VERSION_V2, Implementation("test", "1")))
                        val session = client.newSession("/tmp", operations = object : ClientSessionOperations {
                            override suspend fun requestPermission(request: RequestPermissionRequest) = RequestPermissionResponse(RequestPermissionOutcome.Selected(request.options.first().optionId))
                        })
                        val updates = Channel<SessionUpdate>(Channel.UNLIMITED)
                        val collecting = scope.launch { session.updates.collect { updates.send(it.update) } }
                        session.prompt(listOf(ContentBlock.Text("hello")))
                        backend.started.await()
                        assertEquals(ExecutionPhase.Running, backend.state.phase)
                        backend.edit { it.copy(phase = ExecutionPhase.RequiresAction, pending = listOf(PendingInteraction.HarnessApproval(InteractionId("approval"), "Run", null, listOf(ExternalApprovalOption("allow_once", "Allow once", "allow_once"))))) }
                        backend.approval.await()
                        backend.edit { it.copy(phase = ExecutionPhase.RequiresAction, pending = listOf(PendingInteraction.Questions(InteractionId("form"), ToolCallId("tool"), "Name", listOf(Question("name", "Name"))))) }
                        backend.form.await()
                        assertEquals(mapOf("name" to listOf("Ada")), (backend.answers.last().answer as InteractionAnswer.Questions).answers)
                        assertEquals(InteractionAnswer.Harness(buildJsonObject { put("optionId", "allow_once") }), backend.answers.first().answer)
                        backend.edit { it.copy(phase = ExecutionPhase.RequiresAction, pending = listOf(PendingInteraction.Connect(InteractionId("link"), ToolCallId("tool"), AgentId("native"), "service"))) }
                        backend.link.await()
                        assertEquals(InteractionAnswer.Connect(false), backend.answers.last().answer)
                        backend.linkRetried.await()
                        assertEquals(2, backend.answers.count { it.requestId == InteractionId("link") })
                        assertEquals(ExecutionPhase.Running, backend.state.phase, "a failed answer is retried while the interaction is pending")
                        backend.state = ExecutionSnapshot(SessionId("s"), messages = listOf(ExecutionMessage("u", "user", "hello"), ExecutionMessage("a", "assistant", "reply"), ExecutionMessage("t", "tool", "tool", ProtocolJson.encodeToJsonElement(SessionEntry.serializer(), SessionEntry.ToolCall(ToolCallId("t"), "tool", "{}")))))
                        val received = mutableListOf<SessionUpdate>()
                        do { val update = updates.receive(); received.add(update) } while (update !is SessionUpdate.StateUpdate || update.state !is StateUpdate.Idle)
                        assertTrue(received.any { it is SessionUpdate.AgentMessage })
                        assertTrue(received.any { it is SessionUpdate.ToolCallUpdate })
                        assertTrue(received.any { it is SessionUpdate.UserMessage })
                        session.prompt(listOf(ContentBlock.Text("wait")))
                        session.cancel()
                        var terminal: StateUpdate.Idle? = null
                        while (terminal == null) {
                            val update = updates.receive()
                            terminal = (update as? SessionUpdate.StateUpdate)?.state as? StateUpdate.Idle
                        }
                        assertEquals(StopReason.Cancelled, terminal.stopReason)
                        assertEquals(listOf("s"), backend.stopped)
                        collecting.cancel()
                    } finally { server.close(); peer.close(); scope.cancel() }
                }
            }
        }

        test("failed delivery retries the cached answer without prompting again") {
            with(it) {
                val backend = FakeExecution().apply { refuse = 2 }
                val prompts = AtomicInteger()
                acp(backend, prompts) { updates ->
                    backend.approval.await()
                    assertEquals(3, backend.answers.size)
                    assertEquals(1, prompts.get())
                    assertEquals(1, backend.answers.map { it.answer }.toSet().size)
                }
            }
        }

        test("persistent failure ends the prompt and stops the execution") {
            with(it) {
                val backend = FakeExecution().apply { refuse = Int.MAX_VALUE }
                val prompts = AtomicInteger()
                acp(backend, prompts) { updates ->
                    while (true) { val update = updates.receive(); if (update is SessionUpdate.StateUpdate && update.state is StateUpdate.Idle) break }
                    assertEquals(3, backend.answers.size)
                    assertEquals(1, prompts.get())
                    assertEquals(listOf("s"), backend.stopped)
                }
            }
        }

        test("rejected answer for a staged interaction is not a failure") {
            with(it) {
                val second = approval.copy(id = InteractionId("ask2"))
                val backend = FakeExecution().apply { staleStage = true }
                val prompts = AtomicInteger()
                val ticks = Channel<Unit>()
                acp(backend, prompts, awaitPoll = { ticks.receive() }) { updates ->
                    backend.edit { it.copy(pending = listOf(approval, second)) }
                    backend.step = "first poll"
                    ticks.send(Unit)
                    backend.step = "both answered"
                    repeat(2) { backend.answered.receive() }
                    backend.step = "later polls"
                    repeat(6) { ticks.send(Unit) }
                    assertTrue(backend.stopped.isEmpty(), "a staged answer must not stop the execution")
                    assertEquals(1, backend.answers.count { it.requestId == approval.id })
                    backend.edit { it.copy(phase = ExecutionPhase.Idle, pending = emptyList(), staged = emptySet()) }
                    backend.step = "end turn"
                    coroutineScope {
                        // The poll that took the last tick may already see Idle and end the loop.
                        val nudge = launch { ticks.send(Unit) }
                        while (true) { val update = updates.receive(); if (update is SessionUpdate.StateUpdate && (update.state as? StateUpdate.Idle)?.stopReason == StopReason.EndTurn) break }
                        nudge.cancel()
                    }
                    assertTrue(backend.stopped.isEmpty())
                }
            }
        }

        test("unstaged interaction is redelivered from the cache") {
            with(it) {
                val backend = FakeExecution().apply { keepPending = true }
                val prompts = AtomicInteger()
                val ticks = Channel<Unit>()
                acp(backend, prompts, awaitPoll = { ticks.receive() }) { updates ->
                    ticks.send(Unit)
                    backend.answered.receive()
                    backend.edit { it.copy(staged = setOf(approval.id)) }
                    repeat(5) { ticks.send(Unit) }
                    assertEquals(1, backend.answers.size, "a staged answer is not resent")
                    backend.edit { it.copy(staged = emptySet()) }
                    ticks.send(Unit)
                    backend.answered.receive()
                    assertEquals(1, prompts.get())
                    assertEquals(backend.answers[0], backend.answers[1])
                }
            }
        }
    }
}
