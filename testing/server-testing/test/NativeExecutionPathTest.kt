package kinuvo.testing.server

import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.routine.RoutineOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import kinuvo.client.KinuvoClient
import kinuvo.harness.AgentDoc
import kinuvo.harness.RunKind
import kinuvo.testing.harness.awaitCondition
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.session.SubscribeParams
import kinuvo.protocol.session.HistoryParams
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.routine.RoutineParams
import kinuvo.protocol.routine.RunStatus
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionParams
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.approval.approval
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The built-in harness is one more [kinuvo.harness.ExecutionFactory]: every run of an Agent starts from a prompt with a run kind. */
private class NativeExecutionPathTestFixture {
    val deploy = FakeTool("deploy", Risk.High, reason = "Pushes to production") { "deployed" }

    fun KinuvoClient.entries(sessionId: SessionId) =
        events(SessionOperations.Updates).filter { it.sessionId == sessionId }.mapNotNull { (it.change as? SessionChange.Entry)?.entry }

    suspend inline fun <reified E : SessionEntry> ReceiveTurbine<SessionEntry>.awaitEntry(): E {
        while (true) (awaitItem() as? E)?.let { return it }
    }
}

val NativeExecutionPathTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { NativeExecutionPathTestFixture() } asContextForEach {
        test("a chat turn runs its tool after an approval and commits the transcript") {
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
                        val approvals = client.events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Item)?.event?.approval }
                        approvals.test {
                            client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("work"), session.id))
                            client.call(ChatOperations.Send, SendParams(AgentId("work"), session.id, "please deploy"))
                            val approval = awaitItem()
                            assertEquals("deploy", approval.toolCallName)
                            assertEquals(SessionStatus.Waiting, client.call(SessionOperations.Get, SessionParams(AgentId("work"), session.id)).status)
                            client.entries(session.id).test {
                                assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                                assertEquals("deployed", awaitEntry<SessionEntry.ToolResult>().output)
                                assertEquals("Done", awaitEntry<SessionEntry.AssistantMessage>().text)
                                cancelAndIgnoreRemainingEvents()
                            }
                            cancelAndIgnoreRemainingEvents()
                        }
                        awaitCondition("the run to end", 5.seconds) { client.call(SessionOperations.Get, SessionParams(AgentId("work"), session.id)).status == SessionStatus.Idle }
                        val transcript = client.call(SessionOperations.History, HistoryParams(AgentId("work"), session.id, 100)).map { it.entry }
                            .filter { it is SessionEntry.UserMessage || it is SessionEntry.ToolCall || it is SessionEntry.ToolResult || it is SessionEntry.AssistantMessage }
                        assertEquals(listOf("UserMessage", "ToolCall", "ToolResult", "AssistantMessage"), transcript.map { it::class.simpleName })
                        val sent = server.prompts.inputs.single()
                        assertIs<RunKind.Chat>(sent.kind)
                        assertEquals("please deploy", sent.text)
                    }
                }
            }
        }

        test("a routine run starts as a routine kind and reports its outcome") {
            with(it) {
                val server = TestServer.start(
                    script = { on("Summarize the news") { toolCall("routine_report", """{"outcome":"report","summary":"Two things are new"}"""); reply("Reported") } },
                    schedule = true,
                    scenario = { routine(agent("work"), "Brief", "Summarize the news") },
                )
                server.use {
                    withContext(Dispatchers.Default) {
                        val client = server.client().also { it.connect() }
                        val routine = client.call(RoutineOperations.List, AgentRef(AgentId("work"))).single { it.name == "Brief" }
                        val ran = async(start = CoroutineStart.UNDISPATCHED) { client.events(RoutineOperations.RoutineRan).first() }
                        client.call(RoutineOperations.Run, RoutineParams(AgentId("work"), routine.id))
                        val result = ran.await()
                        assertEquals(RunStatus.Ok, result.status)
                        assertEquals("Two things are new", result.summary)
                        val sent = server.prompts.inputs.single()
                        assertEquals(routine.id, assertIs<RunKind.Routine>(sent.kind).turn.ref.id)
                        val outcome = client.call(SessionOperations.History, HistoryParams(AgentId("work"), result.sessionId!!, 100)).map { it.entry }.filterIsInstance<SessionEntry.Outcome>().single()
                        assertTrue(outcome.report)
                        assertEquals("Two things are new", outcome.summary)
                    }
                }
            }
        }

        test("a reflection runs through the harness's reflect entry and saves memory") {
            with(it) {
                val server = TestServer.start(
                    script = {
                        on("Perform only the Memory stage") {
                            toolCall("memory", """{"target":"memory","operations":[{"action":"add","content":"Clear the cache after changing the SDK"}]}""")
                            reply("Saved")
                        }
                    },
                    scenario = { agent("work") },
                )
                server.use {
                    val agent = server.harness.store.agents().single { it.id.value == "work" }
                    val result = server.harness.reflect(agent, SessionId("s1"), listOf(SessionEntry.UserMessage("Remember to clear the cache after changing the SDK")))
                    assertEquals(null, result.error)
                    assertEquals(1, result.memory)
                    assertTrue("Clear the cache after changing the SDK" in server.harness.docs.read(AgentId("work"), AgentDoc.Memory))
                    assertEquals(listOf(SessionId("s1")), server.prompts.reflections)
                    assertTrue(server.prompts.inputs.isEmpty())
                    Unit
                }
            }
        }
    }
}
