package kinuvo.testing.server

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kotlin.time.Duration.Companion.seconds
import kinuvo.testing.harness.awaitValue
import kinuvo.testing.harness.awaitCondition
import kinuvo.harness.Agent
import kinuvo.harness.AgentConfig
import kinuvo.client.KinuvoClient
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.Question
import kinuvo.protocol.approval.QuestionKind
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kinuvo.server.execution.ExecutionRecovery
import kinuvo.server.execution.ExecutionRecoveryStore
import kinuvo.testing.harness.TemporaryDirectories
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private suspend fun KinuvoClient.history(agent: AgentId, session: SessionId) =
    call(SessionOperations.History, HistoryParams(agent, session, 100)).map { it.entry }

private val customModes = ExecutionCapabilities(cancel = true, questions = true, approvals = true,
    options = listOf(HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, listOf("ask", "yolo").map { HarnessOptionValue(it, it) })))

/** Runs [first] in a loose custom-harness mode. */
private suspend fun KinuvoClient.looseRun(agent: AgentId, session: SessionId, first: String = "First question") {
    call(SessionOperations.Configure, ConfigureSessionParams(agent, session, SessionSettings(approvals = "full")))
    call(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session, "fake", "mode", "yolo"))
    awaitValue("the earlier run to end", 5.seconds) { runCatching { call(ChatOperations.Send, SendParams(agent, session, first)) }.getOrNull() }
}

/** Runs [first] in a loose custom-harness mode to completion, including a delivery queued behind an earlier run, then removes the mode to exercise session replacement. */
private suspend fun KinuvoClient.looseRunThenLower(server: TestServer, agent: AgentId, session: SessionId, first: String = "First question") {
    looseRun(agent, session, first)
    awaitCondition("the run to be delivered and end", 5.seconds) {
        val entries = history(agent, session)
        entries.any { it is SessionEntry.UserMessage && it.text == first } && entries.count { it is SessionEntry.RunStarted } == entries.count { it is SessionEntry.RunEnded }
    }
    lower(server, agent, session)
}

private suspend fun KinuvoClient.lower(server: TestServer, agent: AgentId, session: SessionId) {
    val lowered = awaitValue("the run to end and the tolerance to lower", 5.seconds) {
        runCatching { server.dropMode(agent, session) }.getOrNull()
    }
    assertEquals(null, lowered.settings.harnessOptions["fake"]?.get("mode"))
}

private suspend fun TestServer.dropMode(agent: AgentId, session: SessionId) =
    harness.updateSettings(Agent(agent, "External", AgentConfig(approvals = "full")), session) {
        it.copy(approvals = "default", harnessOptions = it.harnessOptions - "fake")
    }

/** Sends [text] and returns what the harness's latest native session was prompted with. */
private suspend fun KinuvoClient.promptedWith(harness: FakeHarness, agent: AgentId, session: SessionId, text: String): String {
    val before = harness.sessions.sumOf { it.prompts.size }
    awaitValue("the earlier run to end", 5.seconds) { runCatching { call(ChatOperations.Send, SendParams(agent, session, text)) }.getOrNull() }
    awaitCondition("the prompt", 5.seconds) { harness.sessions.sumOf { it.prompts.size } > before }
    return harness.sessions.last().prompts.last().text
}

private fun assertHandoff(prompt: String, last: String = "Second") {
    assertTrue(prompt.startsWith("<kinuvo_handoff") && "new session of the same harness" in prompt && "First question" in prompt && prompt.endsWith(last), prompt)
}

private suspend fun KinuvoClient.phase(session: SessionId) = call(ExecutionOperations.Snapshot, ExecutionRef(session.value)).phase

private val dropping: suspend FakeExternalSession.(String) -> Unit = { prompt -> if (prompt.endsWith("Drop")) { say("Partial"); disconnect() } else reply("Done") }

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
                val session = client.call(SessionOperations.Create, AgentRef(agent))
                client.call(ChatOperations.Send, SendParams(agent, session.id, "please run it"))
                val request = awaitValue("an approval", 5.seconds) { server.harness.log.pending(session.id).firstOrNull() }
                assertFailsWith<Exception> { client.call(SessionOperations.Respond, RespondParams(session.id, request.id, InteractionAnswer.Questions(emptyMap()))) }
                assertTrue(client.history(agent, session.id).none { it is SessionEntry.InteractionResolved })
                val answers = (1..3).map { async { client.call(SessionOperations.Respond, RespondParams(session.id, request.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))) } }.awaitAll()
                assertEquals(1, answers.count { it })
                awaitCondition("the run to end", 5.seconds) { client.history(agent, session.id).any { it is SessionEntry.RunEnded } }
                assertFalse(client.call(SessionOperations.Respond, RespondParams(session.id, request.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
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
                val pending = awaitValue("a pending request", 5.seconds) { client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value)).pending.firstOrNull() }
                assertTrue(client.call(SessionOperations.Respond, RespondParams(session.id, pending.id, InteractionAnswer.Questions(emptyMap()))))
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
                assertFailsWith<Exception> { device.call(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "effort", "high")) }

                val saved = client.call(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "effort", "high"))
                assertEquals(mapOf("fake" to mapOf("effort" to "high")), saved.settings.harnessOptions)
                assertEquals(listOf("effort" to "high"), harness.sessions.single().options)
                assertFailsWith<Exception> { client.call(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "effort", "broken")) }
                assertEquals("high", client.call(SessionOperations.Get, SessionParams(agent, session.id)).settings.harnessOptions["fake"]?.get("effort"))
                assertFailsWith<Exception> { client.call(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "effort", "yolo")) }
                client.call(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "mode", "plan"))
                client.call(ChatOperations.Send, SendParams(agent, session.id, "Go"))
                awaitCondition("the prompt", 5.seconds) { harness.sessions.single().prompts.isNotEmpty() }
                assertEquals(mapOf("effort" to "high", "mode" to "plan"), harness.sessions.single().prompts.single().options)

                val chat = client.call(SessionOperations.Create, AgentRef(AgentId("default")))
                server.harness.log.append(AgentId("default"), chat.id, SessionEntry.Settings(SessionSettings(connectionId = "fake")))
                val kept = client.call(SessionOperations.Configure, ConfigureSessionParams(AgentId("default"), chat.id, SessionSettings(model = null)))
                assertEquals("fake", kept.settings.connectionId)
                val cleared = client.call(SessionOperations.Configure, ConfigureSessionParams(AgentId("default"), chat.id, SessionSettings(), clearConnection = true))
                assertEquals(null, cleared.settings.connectionId)
            }
        }
    }

    test("bypass never qualifies while a proven mode preserves Strict", testConfig = TestConfig.testScope(true)) {
        val modes = listOf(HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, listOf("default", "acceptEdits", "plan", "bypassPermissions").map { HarnessOptionValue(it, it) }))
        val harness = FakeHarness("fake", capabilities = ExecutionCapabilities(cancel = true, questions = true, approvals = true, options = modes))
        val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent)
                val client = server.client().also { it.connect() }
                fun option(value: String) = SetHarnessOptionParams(agent, session.id, "fake", "mode", value)
                client.call(SessionOperations.SetHarnessOption, option("plan"))
                assertFailsWith<Exception> { client.call(SessionOperations.SetHarnessOption, option("bypassPermissions")) }
                client.call(SessionOperations.Configure, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "full")))
                assertFailsWith<Exception> { client.call(SessionOperations.SetHarnessOption, option("bypassPermissions")) }
                val lowered = client.call(SessionOperations.Configure, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "default")))
                assertEquals("plan", lowered.settings.harnessOptions["fake"]?.get("mode"))
                assertEquals("mode" to "plan", harness.sessions.single().options.last())
                client.call(ChatOperations.Send, SendParams(agent, session.id, "Go"))
                awaitCondition("the prompt", 5.seconds) { harness.sessions.single().prompts.isNotEmpty() }
                assertEquals("plan", harness.sessions.single().prompts.single().options["mode"])

                client.call(SessionOperations.Configure, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "relaxed")))
                client.call(SessionOperations.SetHarnessOption, option("acceptEdits"))
                assertEquals("mode" to "acceptEdits", harness.sessions.single().options.last())
                val strict = client.call(SessionOperations.Configure, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "strict")))
                assertEquals("acceptEdits", strict.settings.harnessOptions["fake"]?.get("mode"))
                assertEquals("mode" to "acceptEdits", harness.sessions.single().options.last())
            }
        }
    }
    test("dropping a custom harness's mode restarts its native session, which gets a handoff", testConfig = TestConfig.testScope(true)) {
        val harness = FakeHarness("fake", capabilities = customModes) { prompt ->
            if (prompt == "Wait") askQuestions("Hold on", Question("ok", "OK", QuestionKind.Number))
            reply("Done")
        }
        val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent)
                val client = server.client().also { it.connect() }
                client.call(SessionOperations.Configure, ConfigureSessionParams(agent, session.id, SessionSettings(approvals = "full")))
                client.call(SessionOperations.SetHarnessOption, SetHarnessOptionParams(agent, session.id, "fake", "mode", "yolo"))
                client.call(ChatOperations.Send, SendParams(agent, session.id, "Wait"))
                val pending = awaitValue("the question", 5.seconds) { client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value)).pending.firstOrNull() }
                assertFailsWith<Exception> { server.dropMode(agent, session.id) }
                client.call(SessionOperations.Respond, RespondParams(session.id, pending.id, InteractionAnswer.Questions(emptyMap())))

                client.looseRunThenLower(server, agent, session.id)
                assertEquals(listOf<String?>(null, null), harness.opened)
                assertEquals("fake-2", client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value)).externalSessionId)
                assertHandoff(client.promptedWith(harness, agent, session.id, "Second"))
                assertEquals("Third", client.promptedWith(harness, agent, session.id, "Third"))
                val history = client.history(agent, session.id)
                assertEquals(1, history.count { it is SessionEntry.Notice && it.code == "harness_session_restarted" })
                assertEquals(1, history.count { it is SessionEntry.ContextHandoff })
            }
        }
    }

    test("a restart between the mode drop and the next prompt doesn't revive the old native session", testConfig = TestConfig.testScope(true)) {
        TemporaryDirectories().use { directories ->
            val home = Path(directories.create("kinuvo-restart").toString())
            val harness = FakeHarness("fake", capabilities = customModes)
            val agent = AgentId("ext")
            val session = TestServer.start(home = home, harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") }).use { server ->
                withContext(Dispatchers.Default) {
                    val session = server.startSession(agent)
                    server.client().also { it.connect() }.looseRunThenLower(server, agent, session.id)
                    session.id
                }
            }
            TestServer.start(home = home, harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") }).use { server ->
                withContext(Dispatchers.Default) {
                    val client = server.client().also { it.connect() }
                    client.call(ExecutionOperations.Resume, ExecutionRef(session.value))
                    assertFalse("fake-1" in harness.opened, harness.opened.toString())
                    assertHandoff(client.promptedWith(harness, agent, session, "Second"))
                }
            }
        }
    }

    test("a fresh native session that fails to open isn't replaced by the old one", testConfig = TestConfig.testScope(true)) {
        val harness = FakeHarness("fake", capabilities = customModes)
        val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent)
                val client = server.client().also { it.connect() }
                harness.failingOpens.set(1)
                client.looseRunThenLower(server, agent, session.id)
                assertEquals(ExecutionPhase.Lost, client.call(ExecutionOperations.Snapshot, ExecutionRef(session.id.value)).phase)
                client.call(ExecutionOperations.Resume, ExecutionRef(session.id.value))
                assertEquals(listOf<String?>(null, null, null), harness.opened)
                assertHandoff(client.promptedWith(harness, agent, session.id, "Second"))
            }
        }
    }
    test("a reset whose settings fail to save never reopens the old native session, even after a restart", testConfig = TestConfig.testScope(true)) {
        TemporaryDirectories().use { directories ->
            val home = Path(directories.create("kinuvo-reset-crash").toString())
            val harness = FakeHarness("fake", capabilities = customModes)
            val agent = AgentId("ext")
            val session = TestServer.start(home = home, harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") }).use { server ->
                withContext(Dispatchers.Default) {
                    val session = server.startSession(agent).id
                    val client = server.client().also { it.connect() }
                    client.looseRun(agent, session)
                    val real = server.harness.settingsCommit
                    server.harness.settingsCommit = { a, id, old, new, commit -> real(a, id, old, new) { error("disk full") } }
                    awaitValue("the save to fail", 5.seconds) {
                        runCatching { server.dropMode(agent, session) }
                            .exceptionOrNull()?.takeUnless { "Stop the run" in it.message.orEmpty() }
                    }
                    assertEquals("yolo", client.call(SessionOperations.Get, SessionParams(agent, session)).settings.harnessOptions["fake"]?.get("mode"))
                    assertEquals(ExecutionPhase.Lost, client.phase(session))
                    session
                }
            }
            TestServer.start(home = home, harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") }).use { server ->
                withContext(Dispatchers.Default) {
                    val client = server.client().also { it.connect() }
                    client.call(ExecutionOperations.Resume, ExecutionRef(session.value))
                    assertEquals(listOf<String?>(null, null), harness.opened)
                    assertTrue(client.promptedWith(harness, agent, session, "Second").startsWith("<kinuvo_handoff"))
                }
            }
        }
    }

    test("a reset during a resume in flight waits for it, then replaces the resumed native session before any prompt", testConfig = TestConfig.testScope(true)) {
        val harness = FakeHarness("fake", capabilities = customModes, turn = dropping)
        val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent).id
                val client = server.client().also { it.connect() }
                client.looseRun(agent, session, "First question Drop")
                awaitCondition("the drop", 5.seconds) { client.phase(session) == ExecutionPhase.Lost }
                val gate = CompletableDeferred<Unit>()
                harness.openGates += gate
                val resuming = async { client.call(ExecutionOperations.Resume, ExecutionRef(session.value)) }
                awaitCondition("the resume to be opening", 5.seconds) { harness.opened.size == 2 }
                assertEquals("fake-1", harness.opened.last())
                val lowering = async { client.lower(server, agent, session) }
                gate.complete(Unit)
                resuming.await(); lowering.await()
                assertEquals(listOf<String?>(null, "fake-1", null), harness.opened)
                val fresh = harness.sessions.last()
                assertEquals(null, fresh.previous)
                val snapshot = client.call(ExecutionOperations.Snapshot, ExecutionRef(session.value))
                assertEquals(ExecutionPhase.Idle, snapshot.phase)
                assertTrue(snapshot.externalSessionId != null && snapshot.externalSessionId != "fake-1")
                client.call(ChatOperations.Send, SendParams(agent, session, "Second"))
                awaitCondition("the prompt", 5.seconds) { fresh.prompts.isNotEmpty() }
                assertTrue(fresh.prompts.single().text.startsWith("<kinuvo_handoff"))
                assertTrue(harness.sessions.none { it.previous == "fake-1" && it.prompts.isNotEmpty() })
            }
        }
    }

    test("a reset whose intent can't be saved is refused and leaves the Session resumable", testConfig = TestConfig.testScope(true)) {
        var failing = false
        val recovery: (ExecutionRecoveryStore) -> ExecutionRecoveryStore = { saved ->
            object : ExecutionRecoveryStore by saved {
                override suspend fun save(record: ExecutionRecovery) { check(!failing || record.handoff == null) { "disk full" }; saved.save(record) }
            }
        }
        val harness = FakeHarness("fake", capabilities = customModes)
        val server = TestServer.start(harnesses = listOf(harness), recovery = recovery, scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent).id
                val client = server.client().also { it.connect() }
                client.looseRun(agent, session)
                failing = true
                awaitValue("the reset to be refused", 5.seconds) {
                    runCatching { server.dropMode(agent, session) }
                        .exceptionOrNull()?.takeUnless { "Stop the run" in it.message.orEmpty() }
                }
                failing = false
                assertEquals("yolo", client.call(SessionOperations.Get, SessionParams(agent, session)).settings.harnessOptions["fake"]?.get("mode"))
                assertEquals(ExecutionPhase.Lost, client.phase(session))
                client.call(ExecutionOperations.Resume, ExecutionRef(session.value))
                assertEquals(ExecutionPhase.Idle, client.phase(session))
            }
        }
    }

    test("a handoff isn't sent again after a mid-turn drop and resume", testConfig = TestConfig.testScope(true)) {
        val harness = FakeHarness("fake", capabilities = customModes, turn = dropping)
        val server = TestServer.start(harnesses = listOf(harness), scenario = { externalAgent(harness, "ext", "External") })
        server.use {
            withContext(Dispatchers.Default) {
                val agent = AgentId("ext")
                val session = server.startSession(agent).id
                val client = server.client().also { it.connect() }
                client.looseRunThenLower(server, agent, session)
                assertHandoff(client.promptedWith(harness, agent, session, "Second Drop"), "Second Drop")
                awaitCondition("the drop", 5.seconds) { client.phase(session) == ExecutionPhase.Lost }
                client.call(ExecutionOperations.Resume, ExecutionRef(session.value))
                assertEquals("After", client.promptedWith(harness, agent, session, "After"))
            }
        }
    }
}
