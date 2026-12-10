package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kotlin.time.Duration.Companion.seconds
import kinuvo.testing.harness.awaitValue
import kinuvo.testing.harness.awaitCondition
import kinuvo.client.KinuvoClient
import kinuvo.protocol.Api
import kinuvo.protocol.Frame
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.Question
import kinuvo.protocol.approval.QuestionKind
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.connection.ConnectParams
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private suspend fun KinuvoClient.history(agent: AgentId, session: SessionId) =
    call(Api.History, HistoryParams(agent, session, 100)).map { it.entry }

val SessionLogPathTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("a built-in run is bracketed by run boundaries and an approval leaves a decision", testConfig = TestConfig.testScope(true)) {
        val server = TestServer.start(
            plugins = listOf(FakeTools(FakeTool("shell", Risk.Medium, reason = "Runs a test command") { "test" })),
            script = { on("run") { toolCall("shell"); reply("Done") } },
        )
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("default")
                val client = server.client().also { it.connect() }
                val session = client.call(Api.CreateSession, AgentRef(agent))
                client.call(Api.Send, SendParams(agent, session.id, "please run it"))
                val request = awaitValue("an approval", 5.seconds) { server.harness.log.pending(session.id).firstOrNull() }
                assertFailsWith<Exception> { client.call(Api.Respond, RespondParams(session.id, request.id, InteractionAnswer.Questions(emptyMap()))) }
                assertTrue(client.history(agent, session.id).none { it is SessionEntry.InteractionResolved })
                val answers = (1..3).map { async { client.call(Api.Respond, RespondParams(session.id, request.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))) } }.awaitAll()
                assertEquals(1, answers.count { it })
                awaitCondition("the run to end", 5.seconds) { client.history(agent, session.id).any { it is SessionEntry.RunEnded } }
                assertFalse(client.call(Api.Respond, RespondParams(session.id, request.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                val entries = client.history(agent, session.id)
                val started = entries.filterIsInstance<SessionEntry.RunStarted>().single()
                assertEquals("kinuvo", started.connectionId)
                assertEquals("user", started.kind)
                val ended = entries.filterIsInstance<SessionEntry.RunEnded>().single()
                assertEquals(started.runId to RunEndOutcome.Completed, ended.runId to ended.outcome)
                assertTrue(entries.any { it is SessionEntry.Measurement })
                kotlin.test.assertNotNull(ended.usage)
                assertTrue(entries.indexOf(ended) > entries.indexOfLast { it is SessionEntry.Measurement })
                val decision = entries.filterIsInstance<SessionEntry.InteractionResolved>().single()
                assertEquals(listOf(request.id.value, "allow_once", "Runs a test command"), listOf(decision.requestId, decision.decision, decision.summary))
                assertEquals(InteractionAuthority.Kinuvo, decision.authority)
                assertTrue(entries.indexOf(started) < entries.indexOf(decision))
                assertTrue(entries.indexOf(decision) < entries.indexOfFirst { it is SessionEntry.ToolResult && it.id.value == decision.toolCallId })
            }
        }
    }

    test("an external run is bracketed by run boundaries and its question is a harness decision", testConfig = TestConfig.testScope(true)) {
        val harness = FakeHarness("fake") { prompt ->
            askQuestions("Pick a limit", Question("limit", "Limit", QuestionKind.Number))
            reply("Limit accepted")
        }
        val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent, "Start")
                val client = server.client().also { it.connect() }
                val pending = awaitValue("a pending request", 5.seconds) { client.call(Api.ExecutionSnapshot, ExecutionRef(session.id.value)).pending.firstOrNull() }
                assertTrue(client.call(Api.Respond, RespondParams(session.id, pending.id, InteractionAnswer.Questions(emptyMap()))))
                awaitCondition("the run to end", 5.seconds) { client.history(agent, session.id).any { it is SessionEntry.RunEnded } }
                val entries = client.history(agent, session.id)
                val started = entries.filterIsInstance<SessionEntry.RunStarted>().single()
                assertEquals("fake", started.connectionId)
                val ended = entries.filterIsInstance<SessionEntry.RunEnded>().single { it.runId == started.runId }
                assertEquals(RunEndOutcome.Completed, ended.outcome)
                assertEquals("fake-1", ended.nativeRef)
                val decision = entries.filterIsInstance<SessionEntry.InteractionResolved>().single()
                assertEquals(InteractionAuthority.Kinuvo, decision.authority)
                assertEquals("answered", decision.decision)
            }
        }
    }

    test("a client that doesn't tolerate new entry types gets empty context in their place", testConfig = TestConfig.testScope(true)) {
        val server = TestServer.start(script = { on("Hello") { reply("Hi") } })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("default")
                val modern = server.client().also { it.connect() }
                val session = modern.call(Api.CreateSession, AgentRef(agent))
                modern.call(Api.Send, SendParams(agent, session.id, "Hello"))
                awaitCondition("the run to end", 5.seconds) { modern.history(agent, session.id).any { it is SessionEntry.RunEnded } }
                val current = modern.history(agent, session.id)

                val legacy = server.connect()
                suspend fun request(id: String, method: String, params: kotlinx.serialization.json.JsonElement): Frame.Response {
                    legacy.send(Frame.Request(id, method, params))
                    return legacy.incoming.first { it is Frame.Response && it.id == id } as Frame.Response
                }
                val connect = ConnectParams("legacy", pairingCode = server.pairingCode)
                assertTrue(request("1", Api.Connect.name, ProtocolJson.encodeToJsonElement(ConnectParams.serializer(), connect)).ok)
                val page = request("2", Api.History.name, ProtocolJson.encodeToJsonElement(HistoryParams.serializer(), HistoryParams(agent, session.id, 100)))
                val old = ProtocolJson.decodeFromJsonElement(ListSerializer(SessionChange.Entry.serializer()), page.payload).map { it.entry }
                assertEquals(current.size, old.size)
                current.zip(old).forEach { (now, seen) ->
                    if (now is SessionEntry.RunStarted || now is SessionEntry.RunEnded) assertEquals(SessionEntry.Context("", now.writtenAt), seen)
                    else assertEquals(now, seen)
                }
                legacy.close()
            }
        }
    }

    test("a harness option needs management, respects Risk tolerance and reaches the harness", testConfig = TestConfig.testScope(true)) {
        val options = listOf(
            HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, listOf(HarnessOptionValue("plan", "Plan"))),
            HarnessConfigOption("effort", "Effort", HarnessOptionCategory.THOUGHT_LEVEL, listOf(HarnessOptionValue("low", "Low"), HarnessOptionValue("high", "High"), HarnessOptionValue("broken", "Broken"))),
        )
        val harness = FakeHarness("fake", capabilities = ExecutionCapabilities(cancel = true, questions = true, approvals = true, options = options), refusedOptions = setOf("broken"))
        val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent)
                val client = server.client().also { it.connect() }
                val device = server.client("phone").also { it.connect() }
                assertFailsWith<Exception> { device.call(Api.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "effort", "high")) }

                val saved = client.call(Api.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "effort", "high"))
                assertEquals(mapOf("fake" to mapOf("effort" to "high")), saved.settings.harnessOptions)
                assertEquals(listOf("effort" to "high"), harness.sessions.single().options)
                assertFailsWith<Exception> { client.call(Api.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "effort", "broken")) }
                assertEquals("high", client.call(Api.Session, SessionParams(agent, session.id)).settings.harnessOptions["fake"]?.get("effort"))
                assertFailsWith<Exception> { client.call(Api.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "effort", "yolo")) }
                assertFailsWith<Exception> { client.call(Api.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "mode", "plan")) }
                client.call(Api.Send, SendParams(agent, session.id, "Go"))
                awaitCondition("the prompt", 5.seconds) { harness.sessions.single().prompts.isNotEmpty() }
                assertEquals(mapOf("effort" to "high"), harness.sessions.single().prompts.single().options)

                val chat = client.call(Api.CreateSession, AgentRef(AgentId("default")))
                server.harness.log.append(AgentId("default"), chat.id, SessionEntry.Settings(SessionSettings(connectionId = "fake")))
                val kept = client.call(Api.ConfigureSession, ConfigureSessionParams(AgentId("default"), chat.id, SessionSettings(model = null)))
                assertEquals("fake", kept.settings.connectionId)
                val cleared = client.call(Api.ConfigureSession, ConfigureSessionParams(AgentId("default"), chat.id, SessionSettings(), clearConnection = true))
                assertEquals(null, cleared.settings.connectionId)
            }
        }
    }

    test("lowering Risk tolerance clamps a saved and live mode", testConfig = TestConfig.testScope(true)) {
        val modes = listOf(HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, listOf("default", "acceptEdits", "plan", "bypassPermissions").map { HarnessOptionValue(it, it) }))
        val harness = FakeHarness("claude", capabilities = ExecutionCapabilities(cancel = true, questions = true, approvals = true, options = modes), command = listOf("claude-agent-acp"))
        val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent)
                val client = server.client().also { it.connect() }
                fun option(value: String) = SetHarnessOptionParams(agent, session.id, "claude", "mode", value)
                client.call(Api.SetHarnessOption, option("plan"))
                assertFailsWith<Exception> { client.call(Api.SetHarnessOption, option("bypassPermissions")) }
                client.call(Api.ConfigureSession, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "full")))
                client.call(Api.SetHarnessOption, option("bypassPermissions"))
                val lowered = client.call(Api.ConfigureSession, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "default")))
                assertEquals("default", lowered.settings.harnessOptions["claude"]?.get("mode"))
                assertEquals("mode" to "default", harness.sessions.single().options.last())
                client.call(Api.Send, SendParams(agent, session.id, "Go"))
                awaitCondition("the prompt", 5.seconds) { harness.sessions.single().prompts.isNotEmpty() }
                assertEquals("default", harness.sessions.single().prompts.single().options["mode"])

                client.call(Api.ConfigureSession, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "relaxed")))
                client.call(Api.SetHarnessOption, option("acceptEdits"))
                assertEquals("mode" to "acceptEdits", harness.sessions.single().options.last())
                val strict = client.call(Api.ConfigureSession, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "strict")))
                assertEquals("default", strict.settings.harnessOptions["claude"]?.get("mode"))
                assertEquals("mode" to "default", harness.sessions.single().options.last())
            }
        }
    }
}
