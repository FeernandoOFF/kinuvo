@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.operation.Event

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.provider.ProviderOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.session.*
import kinuvo.app.navigation.*
import androidx.lifecycle.ViewModelStore
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.agent.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.model.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.*
import java.util.concurrent.Executors
import kotlin.test.*

/** An external Agent's pending requests reach the Session screen, from a reopened Session and as they arrive. */

private class ExternalPromptsTestFixture {
    val wren = AgentInfo(AgentId("wren"), "Wren", "external", executionKind = ExecutionKind.Acp, connectionId = "codex")
    val urlApproval = PendingInteraction.HarnessApproval(InteractionId("open"), "Open a page", "Reconnect Slack", listOf(ExternalApprovalOption("accept", "Allow", "allow_once")))

    fun withServer(snapshot: LiveState, block: suspend (ConnectedServer, Script) -> Unit) = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            try {
                withContext(main) {
                    withTimeout(15_000) {
                        val reader = object : DeviceReader {
                            override val kinds = emptyList<String>()
                            override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                            override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                        }
                        val script = Script(snapshot)
                        val owner = ConnectedServer(Notifications(listOf(Notifier { script.notices += it })), DeviceAccess(MemoryPreferences(), reader))
                        val client = KinuvoClient("local:test", "test", transport = DirectTransport(script, "", backgroundScoped = true))
                        owner.open(client, "local:test")
                        client.connect()
                        owner.activate()
                        owner.harnesses.state.first { it.catalog != null }
                        try { block(owner, script) } finally {
                            val job = owner.scope.coroutineContext.job
                            owner.close()
                            job.join()
                        }
                    }
                }
            } finally { Dispatchers.resetMain() }
        }
    }

    inner class Script(var snapshot: LiveState) : ScriptRuntime() {

        val actions = mutableListOf<String>()
        val dispatches = mutableListOf<String>()
        var resumeError: String? = null
        var snapshotReads = 0
        var acceptAnswer = true
        var failSend = false
        val sends = mutableListOf<SendParams>()
        val notices = mutableListOf<Notice>()
        override suspend fun handle(request: ScriptRequest) {
            when (request.method) {
                ConnectionOperations.Connect.name -> reply(request, ConnectionOperations.Connect, ConnectResult("token", "test", capabilities = ServerCapabilities("test"), management = true))
                DeviceOperations.Presence.name -> reply(request, DeviceOperations.Presence, Unit)
                AgentOperations.List.name -> reply(request, AgentOperations.List, listOf(wren))
                ProviderOperations.Models.name -> reply(request, ProviderOperations.Models, ModelsCatalog())
                ExecutionOperations.Catalog.name -> reply(request, ExecutionOperations.Catalog, ExecutionCatalog(emptyList(), listOf(AgentRegistration(AgentId("wren"), "Wren", "codex"))))
                ExecutionOperations.Snapshot.name -> { snapshotReads++; error("Snapshot path must not be used") }
                AttachmentOperations.Upload.name -> reply(request, AttachmentOperations.Upload, Attachment("file", "note.txt", "text/plain", 2))
                ChatOperations.Send.name -> {
                    dispatches += request.method
                    sends += ProtocolJson.decodeFromJsonElement(ChatOperations.Send.params, request.params)
                    if (failSend) request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Uncertain submission")))
                    else reply(request, ChatOperations.Send, SendResult(SessionId("s1"), RunId("run"), ""))
                }
                SessionOperations.Respond.name -> reply(request, SessionOperations.Respond, acceptAnswer)
                ExecutionOperations.Resume.name -> {
                    actions += request.method
                    dispatches += request.method
                    if (resumeError != null) {
                        request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, requireNotNull(resumeError))))
                        return
                    }
                    snapshot = snapshot.copy(executionPhase = ExecutionPhase.Idle)
                    reply(request, ExecutionOperations.Resume, ExecutionSnapshot(SessionId("s1")))
                    event(SessionOperations.Updates, SessionUpdate(AgentId("wren"), SessionId("s1"), SessionChange.Snapshot(SessionSnapshot(0, 0, emptyList(), snapshot))))
                }
                ExecutionOperations.Close.name -> {
                    actions += request.method
                    snapshot = snapshot.copy(executionPhase = ExecutionPhase.Lost)
                    reply(request, ExecutionOperations.Close, Unit)
                    event(SessionOperations.Updates, SessionUpdate(AgentId("wren"), SessionId("s1"), SessionChange.Snapshot(SessionSnapshot(0, 0, emptyList(), snapshot))))
                }
                SessionOperations.Get.name -> reply(request, SessionOperations.Get, SessionInfo(SessionId("s1"), AgentId("wren"), "Slack"))
                SessionOperations.Capabilities.name -> reply(request, SessionOperations.Capabilities, SessionCapabilities(0, ServerCapabilities("test", features = setOf(ServerFeature.Attachments)), attachments = mapOf("text/plain" to CapabilityState()), chat = if (snapshot.executionPhase == ExecutionPhase.Lost) CapabilityState.unavailable("Execution ended", "session_lost") else CapabilityState(), execution = ExecutionCapabilities(resume = true, supportedMimeTypes = setOf("text/plain"))))
                SessionOperations.Subscribe.name -> {
                    reply(request, SessionOperations.Subscribe, Unit)
                    event(SessionOperations.Updates, SessionUpdate(AgentId("wren"), SessionId("s1"), SessionChange.Snapshot(SessionSnapshot(0, 0, emptyList(), snapshot))))
                }
                else -> request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unsupported in test: ${request.method}")))
            }
        }
        suspend fun <T> event(type: Event<T>, payload: T) = frames.send(ServerEvent(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload)))
        private suspend fun <P, R> reply(request: ScriptRequest, method: RequestType<P, R>, result: R) {
            request.complete(Outcome.Ok(ProtocolJson.encodeToJsonElement(method.result, result)))
        }
        override suspend fun close() = Unit
    }
}

val ExternalPromptsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ExternalPromptsTestFixture() } asContextForEach {
        test("reopened session and multiple requests use only session updates") {
            with(it) {
                withServer(LiveState(executionPhase = ExecutionPhase.Running, pending = listOf(urlApproval))) { owner, script ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("wren"), SessionId("s1")))
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving }
                            vm.shown()
                            assertIs<PendingInteraction.HarnessApproval>(vm.state.first { it.pending.isNotEmpty() }.pending.single())
                            val request = PendingInteraction.Questions(InteractionId("q"), ToolCallId("t"), "Details", listOf(Question("when", "When?", QuestionKind.Text, default = listOf("Tomorrow"))))
                            script.event(SessionOperations.Updates, SessionUpdate(AgentId("wren"), SessionId("s1"), SessionChange.Item(AgentEvent.InteractionRequested(request))))
                            assertEquals(listOf("open", "q").map(::InteractionId), vm.state.first { it.pending.size == 2 }.pending.map { it.id })
                            script.acceptAnswer = false
                            vm.answerExternal(urlApproval, approvalAnswer("accept"))
                            assertTrue(vm.state.first { it.errors.isNotEmpty() }.errors.last().contains("Already answered"))
                            assertEquals(2, vm.state.value.pending.size)
                            script.event(SessionOperations.Updates, SessionUpdate(AgentId("wren"), SessionId("s1"), SessionChange.Item(AgentEvent.InteractionResolved(InteractionId("open")))))
                            assertEquals(InteractionId("q"), vm.state.first { it.pending.size == 1 }.pending.single().id)
                            assertEquals(0, script.snapshotReads)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("resume and close wait for session updates") {
            with(it) {
                withServer(LiveState(executionPhase = ExecutionPhase.Lost)) { owner, script ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("wren"), SessionId("s1")))
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving && it.capabilities != null }
                            vm.shown()
                            vm.state.first { it.phase == ExecutionPhase.Lost }
                            vm.resumeExternal()
                            vm.state.first { it.phase == ExecutionPhase.Idle && !it.resuming }
                            vm.closeExternal()
                            vm.state.first { it.phase == ExecutionPhase.Lost }
                            assertEquals(listOf(ExecutionOperations.Resume.name, ExecutionOperations.Close.name), script.actions)
                            assertEquals("s1", vm.state.value.route.sessionId?.value)
                            assertEquals(0, script.snapshotReads)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("sending to lost session resumes once before sending only the new message") {
            with(it) {
                withServer(LiveState(executionPhase = ExecutionPhase.Lost)) { owner, script ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("wren"), SessionId("s1")))
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving && it.capabilities != null }
                            vm.shown()
                            vm.state.first { it.phase == ExecutionPhase.Lost }
                            vm.send("Continue here")
                            vm.send("Continue here")
                            vm.state.first { !it.sending && script.sends.isNotEmpty() }
                            assertEquals(listOf(ExecutionOperations.Resume.name, ChatOperations.Send.name), script.dispatches)
                            assertEquals("Continue here", script.sends.single().text)
                            assertEquals("s1", script.sends.single().sessionId?.value)
                            assertEquals(0, script.snapshotReads)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("failed implicit resume retains draft and does not send until retry succeeds") {
            with(it) {
                withServer(LiveState(executionPhase = ExecutionPhase.Lost)) { owner, script ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("wren"), SessionId("s1")))
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving && it.capabilities != null }
                            vm.shown()
                            vm.state.first { it.phase == ExecutionPhase.Lost }
                            script.resumeError = "Resume failed"
                            vm.send("Keep this draft")
                            val failed = vm.state.first { !it.sending && it.unsent == "Keep this draft" }
                            assertEquals("Resume failed", failed.errors.last())
                            assertFalse(failed.resuming)
                            assertTrue(script.sends.isEmpty())
                            script.resumeError = null
                            vm.send("Keep this draft")
                            vm.state.first { !it.sending && script.sends.isNotEmpty() }
                            assertEquals(listOf(ExecutionOperations.Resume.name, ExecutionOperations.Resume.name, ChatOperations.Send.name), script.dispatches)
                            assertEquals("Keep this draft", script.sends.single().text)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("attachment only retry keeps submission identity and voice metadata") {
            with(it) {
                withServer(LiveState()) { owner, script ->
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("wren"), SessionId("s1")))
                    ViewModelStore().run {
                        put("chat", vm)
                        try {
                            vm.state.first { !it.resolving && it.capabilities != null }
                            vm.addAttachments(listOf(UploadAttachmentParams("note.txt", "aGk=")))
                            assertEquals(1, vm.state.value.attachments.size)
                            script.failSend = true
                            vm.send("", voice = true)
                            vm.state.first { it.unsent == "" && !it.sending }
                            script.failSend = false
                            vm.send("", voice = true)
                            vm.state.first { !it.sending && it.unsent == null }
                            assertEquals(2, script.sends.size)
                            assertEquals(script.sends.first().submissionId, script.sends.last().submissionId)
                            assertNotNull(script.sends.last().submissionId)
                            assertEquals(listOf("file"), script.sends.last().attachments)
                            assertEquals("", script.sends.last().text)
                            assertTrue(script.sends.last().voice)
                        } finally { clearAndJoin() }
                    }
                }
            }
        }

        test("idle and lost never announce successful reply") {
            with(it) {
                withServer(LiveState(executionPhase = ExecutionPhase.Running, running = true)) { owner, script ->
                    owner.sessions.view(AgentId("wren"), SessionId("s1")).join()
                    owner.sessions.state.first { it.sessions[SessionId("s1")]?.loaded == true }
                    script.event(SessionOperations.SessionChanged, SessionInfo(SessionId("s1"), AgentId("wren"), "Test", SessionStatus.Running))
                    script.event(SessionOperations.Updates, SessionUpdate(AgentId("wren"), SessionId("s1"), SessionChange.Item(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost))))
                    script.event(SessionOperations.SessionChanged, SessionInfo(SessionId("s1"), AgentId("wren"), "Test", SessionStatus.Idle))
                    owner.sessions.state.first { it.sessions[SessionId("s1")]?.live?.executionPhase == ExecutionPhase.Lost }
                    script.event(SessionOperations.Updates, SessionUpdate(AgentId("wren"), SessionId("s1"), SessionChange.Item(AgentEvent.RunFinished(RunId("lost")))))
                    script.event(SessionOperations.Updates, SessionUpdate(AgentId("wren"), SessionId("s1"), SessionChange.Item(AgentEvent.InteractionRequested(urlApproval))))
                    owner.sessions.state.first { it.sessions[SessionId("s1")]?.live?.pending?.isNotEmpty() == true }
                    assertTrue(script.notices.none { it is Notice.RunFinished })
                }
            }
        }

        test("cancelled turn keeps partial reply without announcing it") {
            with(it) {
                withServer(LiveState(executionPhase = ExecutionPhase.Running, running = true)) { owner, script ->
                    val agent = AgentId("wren")
                    val session = SessionId("s1")
                    owner.sessions.view(agent, session).join()
                    owner.sessions.state.first { it.sessions[session]?.loaded == true }
                    owner.sessions.view(agent, null).join()
                    val reply = SessionEntry.AssistantMessage("Partial reply", "partial")
                    script.event(SessionOperations.Updates, SessionUpdate(agent, session, SessionChange.Entry(0, reply)))
                    script.event(SessionOperations.Updates, SessionUpdate(agent, session, SessionChange.Item(AgentEvent.RunFinished(RunId("cancelled"), cancelled = true))))
                    script.event(SessionOperations.Updates, SessionUpdate(agent, session, SessionChange.Item(AgentEvent.InteractionRequested(urlApproval))))
                    val state = owner.sessions.state.first { it.sessions[session]?.live?.pending?.isNotEmpty() == true }
                    assertEquals(listOf(reply), state.sessions.getValue(session).entries)
                    assertFalse(session in state.finished)
                    assertTrue(script.notices.none { it is Notice.RunFinished })
                }
            }
        }
    }
}
