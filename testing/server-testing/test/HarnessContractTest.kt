package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.client.KinuvoClient
import kinuvo.protocol.Api
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.Question
import kinuvo.protocol.approval.QuestionKind
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.capability.CapabilitiesParams
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.session.*
import kinuvo.protocol.tool.ToolNames
import kinuvo.server.execution.ExecutionRecoveryStore
import kinuvo.server.execution.MemoryExecutionRecovery
import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.awaitCondition
import kinuvo.testing.harness.awaitValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The prompts every harness under contract answers the same way: "hello" replies at once, "slow" replies once the test
 * releases it, "deploy" asks for an approval and "ask" asks a question before replying; anything else replies "Second done".
 */
private object Script {
    const val HELLO = "Hi there"
    const val SLOW = "Finally"
    const val DEPLOYED = "Deployed"
    const val ANSWERED = "Thanks"
    const val OTHER = "Second done"
}

/** One harness under contract: how to start a Server that runs [agent]'s Sessions on it. */
private sealed class Subject(val name: String, val agent: AgentId) {
    /** [restart] starts again on [home], whose Agents already exist; [cut] seeds a Session whose run a crash cut short. */
    abstract suspend fun start(hold: CompletableDeferred<Unit>, home: Path? = null, recovery: ExecutionRecoveryStore = MemoryExecutionRecovery(), restart: Boolean = false, cut: Boolean = false): TestServer

    /** Built-in harness with the scripted model. */
    data object BuiltIn : Subject("built-in", AgentId("work")) {
        override suspend fun start(hold: CompletableDeferred<Unit>, home: Path?, recovery: ExecutionRecoveryStore, restart: Boolean, cut: Boolean) = TestServer.start(
            home = home, recovery = recovery,
            plugins = listOf(FakeTools(FakeTool("deploy", Risk.High, reason = "Pushes to production") { "deployed" })),
            script = {
                on("hello") { reply(Script.HELLO) }
                on("slow") { reply(Script.SLOW, after = hold) }
                on("deploy") { toolCall("deploy"); reply(Script.DEPLOYED) }
                on("ask") { toolCall(ToolNames.ASK_USER, """{"title":"Limit","questions":[{"id":"limit","label":"Limit","kind":"text"}]}"""); reply(Script.ANSWERED) }
                reply(Script.OTHER)
            },
            scenario = {
                if (!restart) agent("work") { it.copy(tools = it.tools + ToolNames.ASK_USER) }.let { agent ->
                    if (cut) session(agent) { entry(SessionEntry.RunStarted("cut", "user", "kinuvo")); user("slow") }
                }
            },
        )
    }

    /** An external ACP-shaped harness driven through the real ExecutionCoordinator. */
    data object External : Subject("external", AgentId("ext")) {
        override suspend fun start(hold: CompletableDeferred<Unit>, home: Path?, recovery: ExecutionRecoveryStore, restart: Boolean, cut: Boolean): TestServer {
            val harness = FakeHarness("fake", capabilities = ExecutionCapabilities(cancel = true, questions = true, approvals = true, resume = true)) { prompt ->
                when {
                    "hello" in prompt -> reply(Script.HELLO)
                    "slow" in prompt -> { hold.await(); reply(Script.SLOW) }
                    "deploy" in prompt -> { askApproval("Deploy?"); reply(Script.DEPLOYED) }
                    "ask" in prompt -> { askQuestions("Limit", Question("limit", "Limit", QuestionKind.Text)); reply(Script.ANSWERED) }
                    else -> reply(Script.OTHER)
                }
            }
            return TestServer.start(home = home, recovery = recovery, harnesses = listOf(harness), scenario = {
                externalAgent(harness, "ext", "External")
                if (cut) lostExternalSession(agent, support = harness.capabilities) { entry(SessionEntry.RunStarted("cut", "user", "fake", nativeRef = "fake-lost")); user("slow") }
            })
        }
    }
}

private class Contract(val subject: Subject, val server: TestServer, val client: KinuvoClient, val session: SessionId) {
    val agent get() = subject.agent

    suspend fun history() = client.call(Api.History, HistoryParams(agent, session, 200)).map { it.entry }
    suspend fun send(text: String, delivery: SendDelivery = SendDelivery.Turn) = client.call(Api.Send, SendParams(agent, session, text, delivery = delivery))
    suspend fun ended(count: Int = 1) = awaitValue("$count run(s) to end", 10.seconds) {
        history().filterIsInstance<SessionEntry.RunEnded>().takeIf { it.size >= count }
    }
    suspend fun running() = awaitCondition("a run to start", 10.seconds) { history().any { it is SessionEntry.RunStarted } && status() == SessionStatus.Running }
    suspend fun status() = client.call(Api.Session, SessionParams(agent, session)).status
    suspend fun capabilities() = client.call(Api.Capabilities, CapabilitiesParams(agent, session))
    suspend fun assistantTexts() = history().filterIsInstance<SessionEntry.AssistantMessage>().map { it.text }

    suspend fun pending(): PendingInteraction = awaitValue("a pending request", 10.seconds) {
        client.call(Api.ExecutionSnapshot, ExecutionRef(session.value)).pending.firstOrNull()
    }

    suspend fun answer(request: PendingInteraction) = client.call(Api.Respond, RespondParams(session, request.id, when (request) {
        is PendingInteraction.HarnessApproval -> InteractionAnswer.Harness(buildJsonObject { put("optionId", request.options.first().id) })
        is PendingInteraction.Questions -> InteractionAnswer.Questions(mapOf("limit" to listOf("3")))
        else -> InteractionAnswer.Approval(ApprovalDecision.AllowOnce)
    }))
}

private suspend fun Subject.contract(hold: CompletableDeferred<Unit> = CompletableDeferred(), body: suspend Contract.() -> Unit) {
    val server = start(hold)
    server.use {
        withContext(Dispatchers.Default) {
            val client = server.client().also { it.connect() }
            val session = client.call(Api.CreateSession, AgentRef(agent)).id
            try { Contract(this@contract, server, client, session).body() } finally { hold.complete(Unit) }
        }
    }
}

/** Entries a chat shows, as (kind, text), for comparing what clients see. */
private fun List<SessionEntry>.visible() = mapNotNull {
    when (it) {
        is SessionEntry.UserMessage -> "user" to it.text
        is SessionEntry.AssistantMessage -> "assistant" to it.text
        is SessionEntry.ToolCall -> "tool_call" to it.name
        is SessionEntry.ToolResult -> "tool_result" to it.output
        else -> null
    }
}

/**
 * The Session-level behaviour both harnesses owe a client, as seen in the Session log and on the wire. Where they differ
 * today the current behaviour is asserted and marked `differs:`, for the shared runner to reconcile.
 */
val HarnessContractTest by testSuite(testConfig = TestConfig.testScope(false)) {
    for (subject in listOf(Subject.BuiltIn, Subject.External)) testSuite(subject.name) {
        test("a plain turn is bracketed by its run and logs the reply", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("hello")
                val ended = ended().single()
                val entries = history()
                val started = entries.filterIsInstance<SessionEntry.RunStarted>().single()
                assertEquals(started.runId to RunEndOutcome.Completed, ended.runId to ended.outcome)
                val reply = entries.indexOfFirst { it is SessionEntry.AssistantMessage && it.text == Script.HELLO }
                assertTrue(entries.indexOf(started) < reply && reply < entries.indexOf(ended), entries.toString())
                awaitCondition("idle", 5.seconds) { status() == SessionStatus.Idle }
            }
        }

        test("a cancelled turn ends Cancelled and the Session goes idle", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("slow")
                running()
                client.call(Api.Stop, StopParams(session))
                assertEquals(RunEndOutcome.Cancelled, ended().single().outcome)
                awaitCondition("idle", 5.seconds) { status() == SessionStatus.Idle }
                assertTrue(Script.SLOW !in assistantTexts())
            }
        }

        test("an answered approval is logged once and the run continues", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("deploy")
                // On the wire both show a harness approval answered with one of its options.
                val request = assertIs<PendingInteraction.HarnessApproval>(pending())
                // differs: inside the Server the built-in harness keeps a Kinuvo Approval; an external one only its option list.
                val kept = server.harness.log.pending(session).single { it.id == request.id }
                if (subject == Subject.BuiltIn) assertIs<PendingInteraction.Approval>(kept) else assertIs<PendingInteraction.HarnessApproval>(kept)
                assertTrue(answer(request))
                assertEquals(RunEndOutcome.Completed, ended().single().outcome)
                val decisions = history().filterIsInstance<SessionEntry.InteractionResolved>()
                assertEquals(listOf(request.id.value), decisions.map { it.requestId })
                assertTrue(Script.DEPLOYED in assistantTexts())
            }
        }

        test("an answered question is logged once and the run continues", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                send("ask")
                val request = assertIs<PendingInteraction.Questions>(pending())
                assertTrue(answer(request))
                assertEquals(RunEndOutcome.Completed, ended().single().outcome)
                assertEquals(listOf(request.id.value), history().filterIsInstance<SessionEntry.InteractionResolved>().map { it.requestId })
                assertTrue(Script.ANSWERED in assistantTexts())
            }
        }

        test("a message queued while busy runs after the first run ends", testConfig = TestConfig.testScope(true)) {
            val hold = CompletableDeferred<Unit>()
            subject.contract(hold) {
                send("slow")
                running()
                if (!capabilities().queue) {
                    // differs: an external harness doesn't queue; a second message while busy is refused.
                    println("SKIP queue: ${subject.name} doesn't advertise queue")
                    assertFailsWith<Exception> { send("second", SendDelivery.Queue) }
                    assertFailsWith<Exception> { send("second") }
                    return@contract
                }
                send("second", SendDelivery.Queue)
                hold.complete(Unit)
                val runs = ended(2)
                assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Completed), runs.map { it.outcome })
                assertEquals(listOf(Script.SLOW, Script.OTHER), assistantTexts())
            }
        }

        test("a steer is taken by the run in flight", testConfig = TestConfig.testScope(true)) {
            val hold = CompletableDeferred<Unit>()
            subject.contract(hold) {
                send("slow")
                running()
                if (!capabilities().steer) {
                    println("SKIP steer: ${subject.name} doesn't advertise steer")
                    assertFailsWith<Exception> { send("adjust", SendDelivery.Steer) }
                    return@contract
                }
                send("adjust", SendDelivery.Steer)
                hold.complete(Unit)
                // A steer that arrives after the run's last model request runs as the next turn.
                assertEquals(listOf(RunEndOutcome.Completed, RunEndOutcome.Completed), ended(2).map { it.outcome })
                awaitCondition("idle", 5.seconds) { status() == SessionStatus.Idle }
                val entries = history()
                assertTrue(entries.any { it is SessionEntry.UserMessage && it.text == "adjust" })
                assertEquals(listOf(Script.SLOW, Script.OTHER), assistantTexts())
            }
        }

        test("a reconnecting client catches up to what the live stream showed", testConfig = TestConfig.testScope(true)) {
            subject.contract {
                val live = mutableListOf<SessionEntry>()
                coroutineScope {
                    val watching = launch(start = CoroutineStart.UNDISPATCHED) {
                        client.events(Api.Update).filter { it.sessionId == session }.mapNotNull { (it.change as? SessionChange.Entry)?.entry }
                            .collect { synchronized(live) { live += it } }
                    }
                    client.call(Api.Subscribe, SubscribeParams(agent, session))
                    send("deploy")
                    answer(pending())
                    ended()
                    awaitCondition("the live stream to show the reply", 5.seconds) { synchronized(live) { live.visible().any { it.second == Script.DEPLOYED } } }
                    watching.cancel()
                }
                val other = server.client("other").also { it.connect() }
                val caughtUp = other.call(Api.History, HistoryParams(agent, session, 200)).map { it.entry }
                assertEquals(synchronized(live) { live.visible() }, caughtUp.visible())
            }
        }

        test("a run cut by a crash is sealed as interrupted on recovery and the Session works again", testConfig = TestConfig.testScope(true)) {
            val server = subject.start(CompletableDeferred(), cut = true)
            server.use {
                withContext(Dispatchers.Default) {
                    val client = server.client().also { it.connect() }
                    val session = client.call(Api.Sessions, SessionsParams(subject.agent)).sessions.single().id
                    Contract(subject, server, client, session).run {
                        val ended = ended().single()
                        assertEquals("cut" to RunEndOutcome.Failed("interrupted"), ended.runId to ended.outcome)
                        // differs: an external Session must be resumed explicitly; a built-in one just takes the next message.
                        if (subject == Subject.External) client.call(Api.ResumeExecution, ExecutionRef(session.value))
                        send("hello")
                        assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                    }
                }
            }
        }

        test("a graceful restart mid-run ends the run and the Session works again", testConfig = TestConfig.testScope(true)) {
            TemporaryDirectories().use { directories ->
                val home = Path(directories.create("kinuvo-contract-restart").toString())
                val recovery = MemoryExecutionRecovery()
                val session = subject.start(CompletableDeferred(), home, recovery).use { server ->
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        val session = client.call(Api.CreateSession, AgentRef(subject.agent)).id
                        Contract(subject, server, client, session).run { send("slow"); running() }
                        session
                    }
                }
                subject.start(CompletableDeferred(), home, recovery, restart = true).use { server ->
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        Contract(subject, server, client, session).run {
                            // differs: stopping the Server cancels a built-in run but loses an external one's connection.
                            val outcome = if (subject == Subject.External) RunEndOutcome.Failed("Harness connection lost") else RunEndOutcome.Cancelled
                            assertEquals(outcome, ended().single().outcome)
                            // differs: an external Session must be resumed explicitly; a built-in one just takes the next message.
                            if (subject == Subject.External) client.call(Api.ResumeExecution, ExecutionRef(session.value))
                            send("hello")
                            assertEquals(RunEndOutcome.Completed, ended(2).last().outcome)
                            assertTrue(Script.HELLO in assistantTexts())
                        }
                    }
                }
            }
        }
    }
}
