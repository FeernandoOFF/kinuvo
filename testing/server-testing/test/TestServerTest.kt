package kinuvo.testing.server

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.session.ChatOperations
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.execution.ExecutionOperations
import kinuvo.protocol.agent.AgentOperations
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.protocol.screen.ScreenOperations
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.board.TaskOperations
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.time.Duration.Companion.seconds
import kinuvo.testing.harness.awaitValue
import kinuvo.testing.harness.awaitCondition
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.test
import kinuvo.client.AuthException
import kinuvo.client.KinuvoClient
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.RunEndOutcome
import kinuvo.protocol.Api
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.approval
import kinuvo.protocol.browser.BrowserOwner
import kinuvo.protocol.browser.BrowserTab
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionsParams
import kinuvo.protocol.board.TaskStatus
import kinuvo.protocol.board.TasksParams
import kinuvo.protocol.knowledge.KnowledgeSearchParams
import kinuvo.protocol.session.SubscribeParams
import kinuvo.protocol.session.HistoryParams
import kinuvo.protocol.model.ModelsParams
import kinuvo.protocol.session.SessionParams
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.execution.ExecutionRef
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.approval.Question
import kinuvo.protocol.approval.QuestionKind
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.knowledge.KnowledgeOperations
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.Dispatchers
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

private class TestServerTestFixture {
    fun KinuvoClient.entries(sessionId: SessionId) =
        events(Api.Update).filter { it.sessionId == sessionId }.mapNotNull { (it.change as? SessionChange.Entry)?.entry }

    suspend inline fun <reified E : SessionEntry> ReceiveTurbine<SessionEntry>.awaitEntry(): E {
        while (true) (awaitItem() as? E)?.let { return it }
    }
}

val TestServerTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { TestServerTestFixture() } asContextForEach {
        test("pairs and serves the seeded agents and sessions", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val server = TestServer.start(scenario = {
                        val agent = agent("e2e", "E2E Agent")
                        withoutDefaultAgent()
                        session(agent, title = "Planning") { user("Plan the week"); assistant("Here is a plan") }
                    })
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client()
                            val connected = client.connect()
                            assertEquals("Test Server", connected.serverName)
                            assertEquals(listOf("E2E Agent"), client.call(AgentOperations.List, Unit).map { it.name })
                            val sessions = client.call(SessionOperations.List, SessionsParams(AgentId("e2e"))).sessions
                            assertEquals(listOf("Planning"), sessions.map { it.title })
                            assertEquals(1, server.spy.count(SessionOperations.List))
                            assertEquals(1, server.spy.count(DeviceOperations.Tools))
                            assertEquals(0, server.spy.count(SessionOperations.Create))
                        }
                    }
                }
            }
        }

        test("streams the scripted reply to a message", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val server = TestServer.start(script = { on("Hello") { reply("Hello from the script") } })
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client().also { it.connect() }
                            val session = client.call(SessionOperations.Create, AgentRef(AgentId("default")))
                            client.entries(session.id).test {
                                client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("default"), session.id))
                                client.call(ChatOperations.Send, SendParams(AgentId("default"), session.id, "Hello there"))
                                assertEquals("Hello there", awaitEntry<SessionEntry.UserMessage>().text)
                                assertEquals("Hello from the script", awaitEntry<SessionEntry.AssistantMessage>().text)
                                cancelAndIgnoreRemainingEvents()
                            }
                            assertEquals(1, server.spy.count(ChatOperations.Send))
                            assertEquals(listOf(DeviceOperations.Tools.name), server.spy.methods.take(1))
                        }
                    }
                }
            }
        }

        test("plays a tool call before the answer", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val server = TestServer.start(script = {
                        on("remember") {
                            toolCall("memory", """{"target":"memory","action":"add","content":"Likes tea"}""")
                            reply("Remembered")
                        }
                    })
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client().also { it.connect() }
                            val session = client.call(SessionOperations.Create, AgentRef(AgentId("default")))
                            client.entries(session.id).test {
                                client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("default"), session.id))
                                client.call(ChatOperations.Send, SendParams(AgentId("default"), session.id, "please remember tea"))
                                assertEquals("memory", awaitEntry<SessionEntry.ToolCall>().name)
                                assertEquals("memory", awaitEntry<SessionEntry.ToolResult>().name)
                                assertEquals("Remembered", awaitEntry<SessionEntry.AssistantMessage>().text)
                                cancelAndIgnoreRemainingEvents()
                            }
                        }
                    }
                }
            }
        }

        test("serves seeded board and knowledge", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val server = TestServer.start(scenario = {
                        task("Plan mobile tests")
                        task("Completed fixture task", status = TaskStatus.Done)
                        note("project", "Kinuvo project", "Testing mobile workflows")
                    })
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client().also { it.connect() }
                            assertEquals(listOf("Plan mobile tests"), client.call(TaskOperations.List, TasksParams()).map { it.title })
                            assertEquals(setOf("Plan mobile tests", "Completed fixture task"), client.call(TaskOperations.List, TasksParams(includeDone = true)).map { it.title }.toSet())
                            assertEquals(listOf("Kinuvo project"), client.call(KnowledgeOperations.Search, KnowledgeSearchParams("Kinuvo")).map { it.title })
                            assertEquals(2, server.spy.count(TaskOperations.List))
                        }
                    }
                }
            }
        }

        test("an already paired token authenticates and a bad code is refused", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val server = TestServer.start()
                    server.use {
                        withContext(Dispatchers.Default) {
                            val token = server.pairDevice("phone")
                            val client = server.client("phone", token = token)
                            client.connect()
                            assertEquals(listOf("phone"), server.auth.devices().map { it.name })
                            client.close()
                            assertFailsWith<AuthException> {
                                KinuvoClient("memory://test-server", "bad", pairingCode = "000000", transport = server.transport()).connect()
                            }
                        }
                    }
                }
            }
        }

        test("lists fake browser tabs and paired computers as screens", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val tab = BrowserTab("tab", AgentId("default"), "Private site", "http://lab.internal")
                    val server = TestServer.start(plugins = listOf(FakeBrowserPlugin(FakeBrowser(listOf(tab)))))
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client().also { it.connect() }
                            server.computer("Pixel")
                            val screens = client.call(ScreenOperations.List, null)
                            assertEquals(setOf("Pixel", "Private site"), screens.map { it.title }.toSet())
                            assertEquals(listOf(AgentId("default")), client.call(ScreenOperations.List, BrowserOwner(AgentId("default"))).mapNotNull { it.ref.owner?.agentId })
                        }
                    }
                }
            }
        }

        test("a fake tool above the tolerance waits for an approval", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val server = TestServer.start(
                        plugins = listOf(FakeTools(FakeTool("shell", Risk.Medium, reason = "Runs a test command") { "test" })),
                        script = { on("run") { toolCall("shell"); reply("Done") } },
                    )
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client().also { it.connect() }
                            val session = client.call(SessionOperations.Create, AgentRef(AgentId("default")))
                            val approvals = client.events(Api.Update).mapNotNull { ((it.change as? SessionChange.Item)?.event?.approval) }
                            approvals.test {
                                client.call(SessionOperations.Subscribe, SubscribeParams(AgentId("default"), session.id))
                                client.call(ChatOperations.Send, SendParams(AgentId("default"), session.id, "please run it"))
                                val request = awaitItem()
                                assertEquals("Runs a test command", request.reason)
                                client.entries(session.id).test {
                                    assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, request.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                                    assertEquals("test", awaitEntry<SessionEntry.ToolResult>().output)
                                    assertEquals("Done", awaitEntry<SessionEntry.AssistantMessage>().text)
                                    cancelAndIgnoreRemainingEvents()
                                }
                                cancelAndIgnoreRemainingEvents()
                            }
                        }
                    }
                }
            }
        }

        test("serves real web socket clients too", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val server = TestServer.start()
                    server.use {
                        withContext(Dispatchers.Default) {
                            val url = server.listen()
                            val client = KinuvoClient(url, "socket-phone", pairingCode = server.pairingCode)
                            client.connect()
                            assertEquals(listOf("default"), client.call(AgentOperations.List, Unit).map { it.id.value })
                            assertEquals(0, server.spy.count(AgentOperations.List))
                            client.close()
                        }
                    }
                }
            }
        }

        test("an external harness asks a question that a client answers", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val harness = FakeHarness("fake") { prompt ->
                        say("Working on $prompt")
                        askQuestions("Pick a limit", Question("limit", "Limit", QuestionKind.Number))
                        reply("Limit accepted")
                    }
                    val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
                    server.use {
                        withContext(Dispatchers.Default) {
                            val session = server.startSession(AgentId("ext"), "Start", title = "External run")
                            val client = server.client().also { it.connect() }
                            assertEquals(true, client.call(ExecutionOperations.CheckConnection, harness.connection).readiness.online)
                            val pending = awaitValue("a pending request", 5.seconds) { client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value)).pending.takeIf { it.isNotEmpty() } }.single()
                            assertIs<PendingInteraction.Questions>(pending)
                            assertEquals(ExecutionPhase.RequiresAction, client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value)).phase)
                            assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, pending.id, InteractionAnswer.Questions(emptyMap()))))
                            awaitCondition("the run to go idle", 5.seconds) { client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value)).phase == ExecutionPhase.Idle }
                            val entries = client.call(SessionOperations.History, HistoryParams(AgentId("ext"), session.id, 100)).map { it.entry }
                            assertEquals(listOf("Working on Start", "Limit accepted"), entries.filterIsInstance<SessionEntry.AssistantMessage>().map { it.text })
                            assertEquals("External run", client.call(SessionOperations.Get, SessionParams(AgentId("ext"), session.id)).title)
                            assertEquals(1, server.spy.count(SessionOperations.Respond))
                            assertEquals(0, server.spy.count(ChatOperations.Send))
                        }
                    }
                }
            }
        }

        test("a lost external session keeps its transcript and an interrupted draft", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val harness = FakeHarness("fake", capabilities = ExecutionCapabilities(supportedMimeTypes = setOf("text/plain")))
                    val server = TestServer.start(harnesses = listOf(harness), scenario = {
                        externalAgent(harness, "ext", "External")
                        lostExternalSession(AgentId("ext"), title = "Lost run", draft = "Half an answer", support = harness.capabilities) {
                            entry(SessionEntry.RunStarted("cut", "user", "fake", nativeRef = "fake-lost")); user("Start"); assistant("Saved reply")
                        }
                    })
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client().also { it.connect() }
                            val session = client.call(SessionOperations.List, SessionsParams(AgentId("ext"))).sessions.single()
                            assertEquals("Lost run", session.title)
                            assertEquals(ExecutionPhase.Lost, client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value)).phase)
                            val notice = client.call(SessionOperations.History, HistoryParams(AgentId("ext"), session.id, 100)).map { it.entry }.filterIsInstance<SessionEntry.Notice>().single()
                            assertEquals("Half an answer", (notice.draft.single() as SessionEntry.AssistantMessage).text)
                            val ended = client.call(SessionOperations.History, HistoryParams(AgentId("ext"), session.id, 100)).map { it.entry }.filterIsInstance<SessionEntry.RunEnded>().single()
                            assertEquals(listOf<Any?>("cut", RunEndOutcome.Failed("interrupted"), "fake-lost"), listOf(ended.runId, ended.outcome, ended.nativeRef))
                        }
                    }
                }
            }
        }

        test("lists fake model providers with their models", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val models = FakeModels(FakeModelProvider("fake", "Fake models", listOf(ModelInfo("m1")), signedIn = true), FakeModelProvider("keyed", "Keyed", needsKey = true))
                    val server = TestServer.start(plugins = listOf(models))
                    server.use {
                        withContext(Dispatchers.Default) {
                            val client = server.client().also { it.connect() }
                            val providers = client.call(ProviderOperations.List, Unit)
                            assertEquals(setOf("fake", "keyed"), providers.map { it.id }.toSet())
                            assertEquals(true, providers.single { it.id == "fake" }.account?.signedIn)
                            assertEquals(false, providers.single { it.id == "keyed" }.apiKey?.configured)
                            assertEquals(listOf("m1"), client.call(ProviderOperations.Models, ModelsParams()).providers.single { it.id == "fake" }.models.map { it.id })
                        }
                    }
                }
            }
        }
    }
}
