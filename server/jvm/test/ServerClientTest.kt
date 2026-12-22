package kinuvo.server.jvm

import kinuvo.testing.fixedSources
import kinuvo.sources.Sources
import kinuvo.sources.clockOf
import kinuvo.sources.system
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.testing.harness.TemporaryDirectories
import app.cash.turbine.ReceiveTurbine
import app.cash.turbine.testIn
import app.cash.turbine.turbineScope
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.seconds
import kotlin.test.assertNotNull
import kinuvo.testing.harness.*
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.client.AuthException
import kinuvo.client.KinuvoClient
import kinuvo.client.KinuvoException
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.server.store.AgentFiles
import kinuvo.server.plugin.exists
import kinuvo.server.store.FileStore
import kinuvo.server.store.RoomSessions
import kinuvo.testing.server.inMemoryDatabase
import kinuvo.server.store.Store
import kinuvo.protocol.session.SessionEntry
import kinuvo.providers.codex.CodexAuth
import kinuvo.server.plugin.PrivateFile
import kinuvo.providers.codex.CodexProvider
import kinuvo.protocol.*
import kinuvo.protocol.agui.AgUiEvent
import kinuvo.protocol.agui.RunOutcome
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.device.*
import kinuvo.protocol.mcp.*
import kinuvo.protocol.routine.*
import kinuvo.protocol.session.*
import kinuvo.protocol.skill.*
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlinx.io.files.Path
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kinuvo.server.lanAddresses
import kinuvo.server.providers.ModelProviders

private val systemSources = Sources.system()

private fun KinuvoClient.approvals() =
    events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Item)?.event?.approval }

private fun KinuvoClient.statuses(sessionId: SessionId) = events(SessionOperations.SessionChanged).filter { it.id == sessionId }.map { it.status }

private val EVENT_TIMEOUT = 10.seconds

private suspend fun <T> ReceiveTurbine<T>.awaitUntil(done: (T) -> Boolean): List<T> = buildList { do { add(awaitItem()) } while (!done(last())) }

private suspend fun KinuvoClient.newSession() = call(SessionOperations.Create, AgentRef(AgentId("default"))).id

/** What a subscription's snapshot held: where its window starts, the entries, the live state and the active run's events. */
private data class CaughtUp(val firstSeq: Int, val entries: List<SessionEntry>, val live: LiveState, val run: List<AgUiEvent> = emptyList())

/** Subscribes to [sessionId] from [after] and collects the snapshot. */
private suspend fun KinuvoClient.catchUp(sessionId: SessionId, after: Int? = 0, limit: Int = 100): CaughtUp {
    lateinit var snapshot: SessionSnapshot
    turbineScope {
        val changes = events(SessionOperations.Updates).filter { it.sessionId == sessionId }.map { it.change }.testIn(this, EVENT_TIMEOUT)
        call(SessionOperations.Subscribe, SubscribeParams(AgentId("default"), sessionId, after, limit))
        snapshot = (changes.awaitUntil { it is SessionChange.Snapshot }.last() as SessionChange.Snapshot).snapshot
        changes.cancelAndIgnoreRemainingEvents()
    }
    return CaughtUp(snapshot.firstSeq, snapshot.entries, snapshot.state, snapshot.run.map { it.event })
}

private class ServerClientTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val home = temporaryDirectories.create("harness-server").toFile()

    /** First turn: call skill_manage (needs an Approval); after the tool result: answer "done". */
    val model = scriptedModel { prompt, _ ->
        val history = prompt.messages
        if (history.toolResults.isEmpty()) flowOf(
            StreamFrame.ToolCallComplete("c1", "skill_manage", """{"action":"create","name":"x","content":"---\nname: x\ndescription: d\n---\nbody"}"""),
            StreamFrame.End(),
        ) else flowOf(StreamFrame.TextDelta("done"), StreamFrame.End())
    }
}

val ServerClientTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ServerClientTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("harness accepts store interface") {
            with(it) {
                val files = FileStore(AgentFiles(Path(home.path)), RoomSessions(inMemoryDatabase(Path(home.path)), fixedSources()))
                val store = object : Store by files {}
                val session = JvmAgentRuntime(Path(home.path), store).newSession(store.agents().single())
                assertEquals(session.id, store.sessions(store.agents().single().id).single().id)
            }
        }

        test("embedded server accepts phone pairing") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path)))
                val port = server.start("0.0.0.0", 0)
                try {
                    assertEquals(lanAddresses(), server.auth.pairing(false)!!.addresses)
                    val phone = KinuvoClient("http://127.0.0.1:$port", "phone", pairingCode = server.auth.currentPairingCode())
                    val connected = withTimeout(10_000) { phone.connect() }
                    assertEquals(server.harness.platform, connected.capabilities.platform)
                    assertEquals(currentPlatform == Platform.MacOS, connected.capabilities.offers(Integration.Tasks, "reminders"))
                    assertEquals("phone", server.auth.devices().single().name)
                    phone.close()
                } finally {
                    server.stop()
                }
            }
        }

        test("pairing advertises only the bound interface") {
            with(it) {
                val host = lanAddresses().firstOrNull() ?: return@test
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path)))
                server.start(host, 0, schedule = false)
                try {
                    assertEquals(listOf(host), server.auth.pairing(false)!!.addresses)
                } finally {
                    server.stop()
                }
            }
        }

        test("loopback binding clears previously advertised addresses") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path)))
                server.auth.addresses = { listOf("192.168.1.2", "100.82.82.99") }
                server.start("127.0.0.1", 0, schedule = false)
                try {
                    assertEquals(emptyList(), server.auth.pairing(false)!!.addresses)
                } finally {
                    server.stop()
                }
            }
        }

        test("paired devices pair others and revoke them") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path)))
                val port = server.start("127.0.0.1", 0)
                val url = "http://127.0.0.1:$port"
                try {
                    withTimeout(10_000) {
                        var phoneToken: String? = null
                        val phone = KinuvoClient(url, "phone", pairingCode = server.auth.currentPairingCode(), onToken = { phoneToken = it })
                        phone.connect()
                        val code = phone.call(DeviceOperations.Pairing, PairingParams())
                        assertEquals(port, code.port)
                        val refreshed = phone.call(DeviceOperations.Pairing, PairingParams(refresh = true))
                        assertTrue(code.code != refreshed.code)
                        val laptop = KinuvoClient(url, "laptop", pairingCode = refreshed.code)
                        laptop.connect()

                        val devices = phone.call(DeviceOperations.Paired, Unit)
                        assertEquals(listOf("phone" to true, "laptop" to false), devices.map { it.name to it.current })
                        assertTrue(devices.all { it.connected })
                        assertTrue(devices.all { it.lastSeen != null })

                        val changed = async(start = CoroutineStart.UNDISPATCHED) { phone.events(DeviceOperations.DevicesChanged).first() }
                        phone.call(DeviceOperations.Revoke, DeviceRef(devices.single { it.name == "laptop" }.id))
                        changed.await()
                        assertEquals(listOf("phone"), server.auth.devices().map { it.name })
                        laptop.state.first { it is kinuvo.client.ConnectionState.Disconnected }
                        laptop.close()

                        phone.call(DeviceOperations.Revoke, DeviceRef(devices.single { it.current }.id))
                        phone.state.first { it is kinuvo.client.ConnectionState.Disconnected && it.rejected }
                        phone.close()
                        assertFailsWith<AuthException> { KinuvoClient(url, "phone", token = phoneToken).connect() }
                        Unit
                    }
                } finally {
                    server.stop()
                }
            }
        }

        test("manages routines and reports their runs") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { scriptedModel { _, _ -> flowOf(StreamFrame.TextDelta("hello"), StreamFrame.End()) } }, sources = systemSources))
                val port = server.start("127.0.0.1", 0)
                try {
                    withTimeout(30_000) {
                        val client = KinuvoClient("http://127.0.0.1:$port", "desk", pairingCode = server.auth.currentPairingCode(), timeZone = "America/New_York")
                        client.connect()
                        assertEquals("America/New_York", server.harness.timeZone.id)
                        val heartbeat = client.call(RoutineOperations.List, AgentRef(AgentId("default"))).single()
                        assertEquals("America/New_York", heartbeat.timeZone)

                        val changed = async(start = CoroutineStart.UNDISPATCHED) { client.events(RoutineOperations.RoutinesChanged).first() }
                        val updated = client.call(RoutineOperations.Update, UpdateRoutineParams(AgentId("default"), heartbeat.id, RoutineSpec(approvals = RoutineApprovals.Auto)))
                        assertEquals(RoutineApprovals.Auto, updated.approvals)
                        assertEquals(updated, changed.await().routines.single())

                        val routine = server.harness.routines.create(server.harness.store.agents().single(), "Greet", "Say hello", kinuvo.protocol.routine.Trigger.Every(60))
                        val ran = async(start = CoroutineStart.UNDISPATCHED) { client.events(RoutineOperations.RoutineRan).first() }
                        client.call(RoutineOperations.Run, RoutineParams(AgentId("default"), routine.id))
                        val result = ran.await()
                        assertEquals(RunStatus.Ok, result.status)
                        val session = client.call(SessionOperations.Get, SessionParams(AgentId("default"), result.sessionId!!))
                        assertEquals(RoutineRef(routine.id, "Greet"), session.routine)
                        assertEquals(listOf(session.id), client.call(SessionOperations.List, SessionsParams(AgentId("default"), routineId = routine.id)).sessions.map { it.id })
                        assertEquals(listOf(session.id), client.call(SessionOperations.List, SessionsParams(AgentId("default"))).sessions.map { it.id })

                        client.call(RoutineOperations.Remove, RoutineParams(AgentId("default"), routine.id))
                        assertEquals(listOf("heartbeat"), client.call(RoutineOperations.List, AgentRef(AgentId("default"))).map { it.id })
                        client.close()
                    }
                } finally {
                    server.stop()
                }
            }
        }

        test("advertises itself to the cli owner only") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), sources = systemSources))
                server.start("0.0.0.0", 0, schedule = false)
                try {
                    server.advertise()
                    val local = LocalServer.read(Path(home.path))!!
                    assertEquals("127.0.0.1", local.host)
                    assertTrue(local.alive)
                    assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(java.nio.file.Path.of(LocalServer.file(Path(home.path)).toString()))))
                } finally {
                    server.stop()
                }
                assertEquals(false, LocalServer.file(Path(home.path)).exists())
            }
        }

        test("keeps to the first free port of its list") {
            with(it) {
                java.net.ServerSocket(0).use { taken ->
                    val free = java.net.ServerSocket(0).use { it.localPort }
                    val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), sources = systemSources))
                    try {
                        assertEquals(free, server.start("0.0.0.0", listOf(taken.localPort, free), schedule = false))
                    } finally {
                        server.stop()
                    }
                    val fallback = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), sources = systemSources))
                    try {
                        assertTrue(fallback.start("0.0.0.0", listOf(taken.localPort), schedule = false) != taken.localPort)
                    } finally {
                        fallback.stop()
                    }
                }
            }
        }

        test("manages agents skills mcp servers and routines") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), sources = systemSources))
                val port = server.start("127.0.0.1", 0, schedule = false)
                try {
                    withTimeout(30_000) {
                        val client = KinuvoClient("http://127.0.0.1:$port", "cli", token = server.auth.sessionToken(), timeZone = "UTC")
                        client.connect()

                        val agentsChanged = async(start = CoroutineStart.UNDISPATCHED) { client.events(AgentOperations.AgentsChanged).first() }
                        assertEquals(AgentInfo(AgentId("work"), "Work", "none"), client.call(AgentOperations.Create, CreateAgentParams(AgentId("work"), name = "Work", cloneFrom = AgentId("default"))))
                        assertEquals(listOf("default", "work"), agentsChanged.await().map { it.id.value })
                        val details = client.call(AgentOperations.Update, UpdateAgentParams(AgentId("work"), model = "gpt-x", tools = listOf("memory"), soul = "Be brief.", avatar = "Lilac Cloud", userNotes = "Name: Alex\nOccupation: Designer"))
                        assertEquals(AgentSettings("gpt-x", "medium", "default", "none", tools = listOf("memory")), details.settings)
                        assertEquals("Be brief.", client.call(AgentOperations.Get, AgentRef(AgentId("work"))).soul)
                        assertEquals("Lilac Cloud", client.call(AgentOperations.List, Unit).first { it.id.value == "work" }.avatar)
                        assertEquals("Name: Alex\nOccupation: Designer", client.call(AgentOperations.Get, AgentRef(AgentId("work"))).userNotes)
                        assertTrue(client.call(AgentOperations.Get, AgentRef(AgentId("work"))).identity.startsWith("# Work"))
                        assertEquals("This Server can't run a shell on 'moon'", assertFailsWith<KinuvoException.InvalidParams> { client.call(AgentOperations.Update, UpdateAgentParams(AgentId("work"), exec = "moon")) }.message)
                        assertFailsWith<KinuvoException.InvalidParams> { client.call(AgentOperations.Create, CreateAgentParams(AgentId("Not Valid"))) }
                        assertEquals("Agent 'work' already exists", assertFailsWith<KinuvoException.Conflict> { client.call(AgentOperations.Create, CreateAgentParams(AgentId("work"))) }.message)
                        val renamed = async(start = CoroutineStart.UNDISPATCHED) { client.events(AgentOperations.AgentsChanged).first() }
                        client.call(AgentOperations.Update, UpdateAgentParams(AgentId("work"), name = "Office"))
                        assertEquals("Office", renamed.await().first { it.id.value == "work" }.name)

                        val skill = "---\nname: notes\ndescription: Take notes\n---\nWrite them down."
                        client.call(SkillOperations.Save, SaveSkillParams(AgentId("work"), "notes", skill, ConfigScope.Shared))
                        client.call(SkillOperations.Save, SaveSkillParams(AgentId("work"), "notes", skill, files = mapOf("ref/a.md" to "A")))
                        val skills = client.call(SkillOperations.List, AgentRef(AgentId("work"))).filter { it.name == "notes" }
                        assertEquals(listOf(ConfigScope.Agent to true, ConfigScope.Shared to false), skills.map { it.scope to it.active })
                        assertEquals(listOf("ref/a.md"), client.call(SkillOperations.Get, SkillParams(AgentId("work"), "notes")).files)
                        assertFailsWith<IllegalStateException> { client.call(SkillOperations.Save, SaveSkillParams(AgentId("work"), "notes", skill, files = mapOf("../x" to ""))) }
                        client.call(SkillOperations.Delete, SkillParams(AgentId("work"), "notes"))
                        assertEquals(ConfigScope.Shared, client.call(SkillOperations.Get, SkillParams(AgentId("work"), "notes")).info.scope)

                        client.call(McpOperations.Save, SaveMcpParams(AgentId("work"), McpServerInfo("docs", ConfigScope.Shared, url = "http://127.0.0.1:1/mcp")))
                        client.call(McpOperations.Save, SaveMcpParams(AgentId("work"), McpServerInfo("docs", command = "definitely-not-a-command", args = listOf("--x"), env = mapOf("K" to "\${K}"))))
                        val mcp = client.call(McpOperations.List, AgentRef(AgentId("work")))
                        assertEquals(listOf(ConfigScope.Agent to true, ConfigScope.Shared to false), mcp.map { it.scope to it.active })
                        assertEquals(mapOf("K" to "\${K}"), mcp.first().env)
                        assertTrue(client.call(McpOperations.Test, McpParams(AgentId("work"), "docs")).error != null)
                        client.call(McpOperations.Remove, McpParams(AgentId("work"), "docs"))
                        assertEquals(listOf(ConfigScope.Shared to true), client.call(McpOperations.List, AgentRef(AgentId("work"))).map { it.scope to it.active })

                        val routine = client.call(RoutineOperations.Create, CreateRoutineParams(AgentId("work"), RoutineSpec(name = "Brief", prompt = "Summarize", cron = "0 9 * * *", activeHours = "08:00-20:00")))
                        assertEquals(Trigger.Cron("0 9 * * *"), routine.trigger)
                        assertEquals("UTC", routine.timeZone)
                        val edited = client.call(RoutineOperations.Update, UpdateRoutineParams(AgentId("work"), routine.id, RoutineSpec(every = "2h", activeHours = "none", enabled = false)))
                        assertEquals(Trigger.Every(120), edited.trigger)
                        assertEquals(null, edited.activeHours)
                        assertEquals(false, edited.enabled)
                        assertFailsWith<IllegalStateException> { client.call(RoutineOperations.Update, UpdateRoutineParams(AgentId("work"), routine.id, RoutineSpec(session = "nope"))) }
                        // Without the Scheduler nothing would pick a "run now" up.
                        assertFailsWith<IllegalStateException> { client.call(RoutineOperations.Run, RoutineParams(AgentId("work"), routine.id)) }

                        client.call(AgentOperations.Delete, AgentRef(AgentId("work")))
                        assertEquals(listOf("default"), client.call(AgentOperations.List, Unit).map { it.id.value })
                        assertEquals("Can't delete the only Agent", assertFailsWith<KinuvoException.Conflict> { client.call(AgentOperations.Delete, AgentRef(AgentId("default"))) }.message)
                        client.close()
                    }
                } finally {
                    server.stop()
                }
            }
        }

        test("pairs streams runs and answers approvals") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { model }, sources = systemSources))
                val port = server.start("127.0.0.1", 0)
                val url = "http://127.0.0.1:$port"
                try {
                    withTimeout(30_000) {
                        assertFailsWith<AuthException> { KinuvoClient(url, "bad", pairingCode = "000000").connect() }

                        var saved: String? = null
                        val client = KinuvoClient(url, "test-phone", pairingCode = server.auth.currentPairingCode(), onToken = { saved = it })
                        client.connect()
                        assertEquals("test-phone", server.auth.devices().single().name)

                        val agents = client.call(AgentOperations.List, Unit)
                        assertEquals(listOf("default"), agents.map { it.id.value })

                        val sessionId = client.newSession()
                        client.catchUp(sessionId)
                        lateinit var sent: SendResult
                        lateinit var changes: List<SessionChange>
                        turbineScope {
                            val streamed = client.events(SessionOperations.Updates).map { it.change }.testIn(this, EVENT_TIMEOUT)
                            val statuses = client.statuses(sessionId).testIn(this, EVENT_TIMEOUT)
                            val approvalRequest = client.approvals().testIn(this, EVENT_TIMEOUT)
                            val result = client.call(ChatOperations.Send, SendParams(AgentId("default"), sessionId, "make a skill"))
                            val approval = approvalRequest.awaitItem()
                            approvalRequest.cancelAndIgnoreRemainingEvents()
                            assertEquals("c1", approval.toolCallId.value)
                            assertTrue(client.call(SessionOperations.Respond, RespondParams(sessionId, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                            // The run's RunEnded entry is logged before its RunFinished event.
                            val streamedChanges = streamed.awaitUntil { ((it as? SessionChange.Run)?.event as? AgUiEvent.RunFinished)?.outcome == RunOutcome.Success() }
                            assertTrue(streamedChanges.any { (it as? SessionChange.Entry)?.entry is SessionEntry.RunEnded })
                            streamed.cancelAndIgnoreRemainingEvents()
                            val observed = buildList { do add(statuses.awaitItem()) while (SessionStatus.Running !in this || last() != SessionStatus.Idle) }
                            assertEquals(listOf(SessionStatus.Running, SessionStatus.Waiting, SessionStatus.Running, SessionStatus.Idle), observed.dropWhile { it == SessionStatus.Idle })
                            statuses.cancelAndIgnoreRemainingEvents()
                            sent = result
                            changes = streamedChanges
                        }
                        val live = changes.filterIsInstance<SessionChange.Entry>().map { it.entry }

                        assertEquals(sent.runId.value, changes.filterIsInstance<SessionChange.Run>().map { it.event }.filterIsInstance<AgUiEvent.RunStarted>().first().runId)
                        assertTrue(live.any { it is SessionEntry.ToolResult && !it.isError }, "$live")
                        assertEquals("done", live.filterIsInstance<SessionEntry.AssistantMessage>().last().text)
                        assertTrue(File(home, "agents/default/skills/x/SKILL.md").isFile)
                        val caught = client.catchUp(sessionId)
                        assertEquals(live, caught.entries.takeLast(live.size))
                        assertEquals(LiveState(), caught.live)
                        val page = client.call(SessionOperations.List, SessionsParams(AgentId("default")))
                        assertNotNull(page.sessions.single().createdAt)
                        assertEquals(SessionInfo(sessionId, AgentId("default"), "make a skill", answered = true, createdAt = page.sessions.single().createdAt, unread = true), page.sessions.single())
                        client.close()

                        // A paired device reconnects with its token, no code needed
                        val again = KinuvoClient(url, "test-phone", token = saved)
                        again.connect()
                        assertEquals(1, again.call(SessionOperations.List, SessionsParams(AgentId("default"))).sessions.size)
                        again.close()
                    }
                } finally {
                    server.stop()
                }
            }
        }

        test("reconnect sees pending approval and can approve or stop") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { model }, sources = systemSources))
                val port = server.start("127.0.0.1", 0)
                val url = "http://127.0.0.1:$port"
                try {
                    withTimeout(30_000) {
                        val token = server.auth.sessionToken()
                        val original = KinuvoClient(url, "phone", token = token).also { it.connect() }
                        val first = original.newSession()
                        original.catchUp(first)
                        val firstRequest = async(start = CoroutineStart.UNDISPATCHED) { original.approvals().first() }
                        original.call(ChatOperations.Send, SendParams(AgentId("default"), first, "make skill"))
                        val approval = firstRequest.await()
                        val queued = original.call(ChatOperations.Send, SendParams(AgentId("default"), first, "again"))
                        original.call(ChatOperations.CancelQueued, CancelQueuedParams(AgentId("default"), first, queued.runId.value))
                        original.close()

                        val reconnected = KinuvoClient(url, "phone", token = token).also { it.connect() }
                        val (_, entries, live) = reconnected.catchUp(first)
                        assertEquals(LiveState(running = true, pending = listOf(approval)), live)
                        val message = entries.filterIsInstance<SessionEntry.UserMessage>().single()
                        assertTrue(message.writtenAt != null)
                        assertEquals(SessionEntry.UserMessage("make skill", writtenAt = message.writtenAt), message)
                        assertEquals("c1", (entries.last() as SessionEntry.ToolCall).id.value)
                        assertEquals(listOf(entries.last()), reconnected.catchUp(first, after = entries.size - 1).entries)
                        assertEquals(SessionStatus.Waiting, reconnected.call(SessionOperations.List, SessionsParams(AgentId("default"))).sessions.single { it.id == first }.status)
                        val idle = async(start = CoroutineStart.UNDISPATCHED) { reconnected.statuses(first).first { it == SessionStatus.Idle } }
                        assertTrue(reconnected.call(SessionOperations.Respond, RespondParams(first, approval.id, InteractionAnswer.Approval(ApprovalDecision.AllowOnce))))
                        idle.await()
                        assertEquals(LiveState(), reconnected.catchUp(first).live)

                        val second = reconnected.newSession()
                        reconnected.catchUp(second)
                        val secondRequest = async(start = CoroutineStart.UNDISPATCHED) { reconnected.approvals().first() }
                        reconnected.call(ChatOperations.Send, SendParams(AgentId("default"), second, "stop me"))
                        val secondApproval = secondRequest.await()
                        assertTrue(secondApproval.id != approval.id)
                        reconnected.close()

                        val afterStop = KinuvoClient(url, "phone", token = token).also { it.connect() }
                        assertEquals(listOf(secondApproval), afterStop.catchUp(second).live.pending)
                        val stopped = async(start = CoroutineStart.UNDISPATCHED) { afterStop.statuses(second).first { it == SessionStatus.Idle } }
                        afterStop.call(ChatOperations.Stop, StopParams(second))
                        stopped.await()
                        val (_, afterEntries, afterLive) = afterStop.catchUp(second)
                        assertEquals(LiveState(), afterLive)
                        assertEquals("Denied (stopped)", afterEntries.filterIsInstance<SessionEntry.ToolResult>().single().output)
                        afterStop.close()
                    }
                } finally {
                    server.stop()
                }
            }
        }

        test("lists agent skills") {
            with(it) {
                File(home, "skills/hidden").apply { mkdirs() }.resolve("SKILL.md")
                    .writeText("---\nname: hidden\ndescription: model only\nuser-invocable: false\n---\nbody")
                File(home, "skills/review").apply { mkdirs() }.resolve("SKILL.md").writeText("---\nname: review\ndescription: Reviews code\n---\nbody")
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { model }, sources = systemSources))
                val port = server.start("127.0.0.1", 0)
                try {
                    withTimeout(30_000) {
                        val client = KinuvoClient("http://127.0.0.1:$port", "phone", token = server.auth.sessionToken()).also { it.connect() }
                        assertEquals(
                            listOf(SkillInfo("hidden", "model only", userInvocable = false, scope = ConfigScope.Shared), SkillInfo("review", "Reviews code", scope = ConfigScope.Shared)),
                            client.call(SkillOperations.List, AgentRef(AgentId("default"))).take(2),
                        )
                        client.close()
                    }
                } finally {
                    server.stop()
                }
            }
        }

        test("only subscribers get session updates") {
            with(it) {
                val server = JvmServerHost(JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { model }, sources = systemSources))
                val port = server.start("127.0.0.1", 0)
                val url = "http://127.0.0.1:$port"
                try {
                    withTimeout(30_000) {
                        val phone = KinuvoClient(url, "phone", token = server.auth.sessionToken()).also { it.connect() }
                        val desktop = KinuvoClient(url, "desktop", token = server.auth.sessionToken()).also { it.connect() }
                        val created = async(start = CoroutineStart.UNDISPATCHED) { phone.events(SessionOperations.SessionChanged).first() }
                        val sessionId = desktop.newSession()
                        assertEquals(sessionId, created.await().id)

                        val phoneUpdates = async(start = CoroutineStart.UNDISPATCHED) { phone.events(SessionOperations.Updates).first() }
                        phone.catchUp(sessionId)
                        phone.call(SessionOperations.Unsubscribe, UnsubscribeParams(sessionId))
                        val phoneUpdatesAfter = async(start = CoroutineStart.UNDISPATCHED) { withTimeoutOrNull(1_000) { phone.events(SessionOperations.Updates).first() } }
                        desktop.catchUp(sessionId)
                        val seen = async(start = CoroutineStart.UNDISPATCHED) {
                            desktop.events(SessionOperations.Updates).mapNotNull { (it.change as? SessionChange.Entry)?.entry as? SessionEntry.UserMessage }.first()
                        }
                        desktop.call(ChatOperations.Send, SendParams(AgentId("default"), sessionId, "hello"))
                        val message = seen.await()
                        assertTrue(message.writtenAt != null)
                        assertEquals(SessionEntry.UserMessage("hello", writtenAt = message.writtenAt), message)
                        assertEquals(sessionId, phoneUpdates.await().sessionId)
                        assertEquals(null, phoneUpdatesAfter.await(), "unsubscribed")
                        phone.close()
                        desktop.close()
                    }
                } finally {
                    server.stop()
                }
            }
        }

        test("pages sessions and entries") {
            with(it) {
                val ticks = AtomicLong(System.currentTimeMillis())
                val ticking = systemSources.copy(clock = clockOf { ticks.getAndAdd(1_100) })
                val harness = JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(ticking, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { model }, sources = ticking)
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0)
                try {
                    withTimeout(30_000) {
                        val client = KinuvoClient("http://127.0.0.1:$port", "phone", token = server.auth.sessionToken()).also { it.connect() }
                        val agent = harness.store.agents().single()
                        val ids = List(3) { harness.store.createSession(agent.id, "i").id }
                        val firstPage = client.call(SessionOperations.List, SessionsParams(AgentId("default"), limit = 2))
                        assertEquals(ids.reversed().take(2) to true, firstPage.sessions.map { it.id } to firstPage.hasMore)
                        val secondPage = client.call(SessionOperations.List, SessionsParams(AgentId("default"), before = firstPage.sessions.last().id, limit = 2))
                        assertEquals(listOf(ids.first()) to false, secondPage.sessions.map { it.id } to secondPage.hasMore)

                        assertFailsWith<IllegalStateException> {
                            client.call(ChatOperations.Send, SendParams(AgentId("default"), SessionId("missing"), "hello"))
                        }

                        val sessionId = ids.last()
                        repeat(5) { harness.store.append(agent.id, sessionId, SessionEntry.UserMessage("m$it")) }
                        val window = client.catchUp(sessionId, after = null, limit = 2)
                        assertEquals(4, window.firstSeq)
                        assertEquals(listOf("m3", "m4"), window.entries.map { (it as SessionEntry.UserMessage).text })
                        val older = client.call(SessionOperations.History, HistoryParams(AgentId("default"), sessionId, before = 4, limit = 2))
                        assertEquals(listOf(2 to "m1", 3 to "m2"), older.map { it.seq to (it.entry as SessionEntry.UserMessage).text })
                        client.close()
                    }
                } finally {
                    server.stop()
                }
            }
        }
    }
}
