@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.operation.Event

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.mcp.McpOperations
import kinuvo.protocol.skill.SkillOperations
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.app.AgentDefaultsTestFixture.Script
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.session.*
import kinuvo.app.agent.*
import kinuvo.app.board.*
import kinuvo.app.navigation.*
import androidx.lifecycle.ViewModelStore
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.agent.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.model.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import java.util.concurrent.Executors
import kotlin.test.*

private class AgentDefaultsTestFixture {
    val serverJobs = mutableListOf<Job>()
    val stores = mutableListOf<ViewModelStore>()
    fun store() = ViewModelStore().also(stores::add)

    fun withOwner(block: suspend (ConnectedServer, MutableList<Notice>, DeviceAccess) -> Unit) = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { main ->
            Dispatchers.setMain(main)
            try {
                withContext(main) {
                    withTimeout(15_000) {
                        val prefs = MemoryPreferences()
                        val reader = object : DeviceReader {
                            override val kinds = emptyList<String>()
                            override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                            override fun read(requestJson: String, completion: (String) -> Unit) = error("Unused")
                        }
                        val notices = mutableListOf<Notice>()
                        val access = DeviceAccess(prefs, reader)
                        val owner = ConnectedServer(Notifications(listOf(Notifier { notices += it })), access)
                        try { block(owner, notices, access) } finally {
                            stores.forEach { it.clearAndJoin() }
                            serverJobs += owner.scope.coroutineContext.job
                            owner.close()
                            serverJobs.forEach { it.join() }
                        }
                    }
                }
            } finally { Dispatchers.resetMain() }
        }
    }

    suspend fun connect(owner: ConnectedServer, script: Script) {
        val client = KinuvoClient("local:test", "test", transport = DirectTransport(script, "", backgroundScoped = true))
        owner.open(client, "local:test")
        serverJobs += owner.scope.coroutineContext.job
        client.connect()
        owner.activate()
    }

    class Script : ScriptRuntime() {

        var settings = AgentSettings("model", "medium", "default", "none")
        var sessionSettings = SessionSettings()
        var revision = 0L
        var holdDetails = false
        val blocked = Channel<Unit>(Channel.UNLIMITED)
        val release = CompletableDeferred<Unit>()
        val sent = Channel<SessionSettings>(Channel.UNLIMITED)
        var deliverySupported = false
        val deliveries = Channel<SendParams>(Channel.UNLIMITED)
        val cancellations = Channel<CancelQueuedParams>(Channel.UNLIMITED)
        suspend fun <T> event(type: Event<T>, payload: T) = frames.send(ServerEvent(type.name, ProtocolJson.encodeToJsonElement(type.payload, payload)))
        val reviews = Channel<ReviewReflectionParams>(Channel.UNLIMITED)
        override suspend fun handle(request: ScriptRequest) {
            when (request.method) {
                Bootstrap.name -> reply(request, Bootstrap, bootstrapResult("token", "defaults", capabilities = ServerCapabilities("test"), management = true))
                DeviceOperations.Presence.name -> reply(request, DeviceOperations.Presence, Unit)
                AgentOperations.List.name -> reply(request, AgentOperations.List, listOf(AgentInfo(AgentId("agent"), "Agent", "none")))
                AgentOperations.Get.name -> {
                    val details = AgentDetails(AgentInfo(AgentId("agent"), "Agent", "none"), settings, "", "")
                    if (holdDetails) { blocked.send(Unit); release.await() }
                    reply(request, AgentOperations.Get, details)
                }
                AgentOperations.Update.name -> {
                    val params = ProtocolJson.decodeFromJsonElement(AgentOperations.Update.params, request.params)
                    revision++
                    settings = settings.copy(model = params.model ?: settings.model, reasoning = params.reasoning ?: settings.reasoning)
                    reply(request, AgentOperations.Update, AgentDetails(AgentInfo(AgentId("agent"), "Agent", "none"), settings, "", ""))
                }
                SessionOperations.Capabilities.name -> reply(request, SessionOperations.Capabilities, SessionCapabilities(revision, ServerCapabilities("test"), queue = deliverySupported, steer = deliverySupported))
                ProviderOperations.Models.name -> reply(request, ProviderOperations.Models, ModelsCatalog())
                ProviderOperations.List.name -> reply(request, ProviderOperations.List, emptyList())
                SkillOperations.List.name -> reply(request, SkillOperations.List, emptyList())
                McpOperations.List.name -> reply(request, McpOperations.List, emptyList())
                SessionOperations.Create.name -> { sessionSettings = SessionSettings(); reply(request, SessionOperations.Create, SessionInfo(SessionId("new"), AgentId("agent"), "New")) }
                SessionOperations.Configure.name -> {
                    sessionSettings = ProtocolJson.decodeFromJsonElement(SessionOperations.Configure.params, request.params).settings
                    reply(request, SessionOperations.Configure, SessionInfo(SessionId("new"), AgentId("agent"), "New", settings = sessionSettings))
                }
                ChatOperations.CancelQueued.name -> { cancellations.send(ProtocolJson.decodeFromJsonElement(ChatOperations.CancelQueued.params, request.params)); reply(request, ChatOperations.CancelQueued, Unit) }
                ChatOperations.Send.name -> { deliveries.send(ProtocolJson.decodeFromJsonElement(ChatOperations.Send.params, request.params)); sent.send(sessionSettings); reply(request, ChatOperations.Send, SendResult(SessionId("new"), RunId("run"), "hello")) }
                SessionOperations.Get.name -> reply(request, SessionOperations.Get, SessionInfo(SessionId("session"), AgentId("agent"), "Review"))
                SessionOperations.ReviewReflection.name -> {
                    reviews.send(ProtocolJson.decodeFromJsonElement(SessionOperations.ReviewReflection.params, request.params))
                    reply(request, SessionOperations.ReviewReflection, Unit)
                }
                SessionOperations.Subscribe.name -> reply(request, SessionOperations.Subscribe, Unit)
                else -> request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unsupported in test: ${request.method}")))
            }
        }
        private suspend fun <P, R> reply(request: ScriptRequest, method: RequestType<P, R>, result: R) {
            request.complete(Outcome.Ok(ProtocolJson.encodeToJsonElement(method.result, result)))
        }
        override suspend fun close() = Unit
    }
}

val AgentDefaultsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { AgentDefaultsTestFixture() } asContextForEach {
        test("delivery capabilities gate sends and queue updates reach the vm") {
            with(it) {
                withOwner { owner, _, _ ->
                    val script = Script()
                    connect(owner, script)
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("agent"), SessionId("session")))
                    store().put("delivery", vm)
                    vm.state.first { it.capabilities != null && !it.resolving }
                    assertFalse(vm.state.value.canQueue)
                    vm.send("blocked", delivery = SendDelivery.Queue)
                    assertTrue(script.deliveries.isEmpty)
                    script.deliverySupported = true
                    script.event(SessionOperations.CapabilitiesChanged, Unit)
                    vm.state.first { it.canQueue && it.canSteer }
                    vm.shown()
                    vm.state.first { it.data != null }
                    val waiting = QueuedMessage("queued", "waiting")
                    script.event(SessionOperations.Updates, SessionUpdate(AgentId("agent"), SessionId("session"), SessionChange.Snapshot(SessionSnapshot(0, 0, emptyList(), LiveState(running = true, queued = listOf(waiting))))))
                    vm.state.first { it.running && it.queued.size == 1 }
                    vm.send("blocked turn")
                    assertTrue(script.deliveries.isEmpty)
                    vm.send("queue", delivery = SendDelivery.Queue)
                    assertEquals(SendDelivery.Queue, script.deliveries.receive().delivery)
                    vm.state.first { !it.sending }
                    vm.send("adjust", delivery = SendDelivery.Steer)
                    assertEquals(SendDelivery.Steer, script.deliveries.receive().delivery)
                    vm.state.first { !it.sending }
                    vm.cancelQueued("queued")
                    assertEquals("queued", script.cancellations.receive().id)
                    script.event(SessionOperations.Updates, SessionUpdate(AgentId("agent"), SessionId("session"), SessionChange.Item(AgentEvent.QueueChanged(emptyList()))))
                    vm.state.first { it.queued.isEmpty() }
                }
            }
        }

        test("reading replaces stops and ignores stale callbacks") {
            with(it) {
                withOwner { owner, _, _ ->
                    connect(owner, Script())
                    val reader = object : Synthesizer {
                        var done: () -> Unit = {}
                        var failure: (String) -> Unit = {}
                        var spoken = ""
                        override fun speak(text: String, onDone: () -> Unit) { spoken = text; done = onDone }
                        override fun speak(text: String, onDone: () -> Unit, onError: (String) -> Unit) { speak(text, onDone); failure = onError }
                        override fun stopSpeaking() { done() }
                    }
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("agent"), null), reader = reader)
                    val store = store()
                    store.put("reading", vm)
                    vm.state.first { !it.resolving }
                    vm.readAloud("one", "**Hello** [world](https://example.com) ![image](x)")
                    assertEquals("Hello world", reader.spoken)
                    val stale = reader.done
                    vm.readAloud("two", "Second")
                    stale()
                    assertEquals("two", vm.state.value.readingAloud)
                    reader.failure("playback failed")
                    assertNull(vm.state.value.readingAloud)
                    assertTrue("playback failed" in vm.state.value.errors)
                    val other = Any()
                    assertTrue(DeviceAudio.acquire(reader, other))
                    vm.readAloud("busy", "Busy")
                    assertNull(vm.state.value.readingAloud)
                    DeviceAudio.release(reader, other)
                    vm.readAloud("voice", "Voice")
                    vm.voiceStarted()
                    assertNull(vm.state.value.readingAloud)
                    vm.readAloud("clear", "Clear")
                    store.clearAndJoin()
                    assertNull(vm.state.value.readingAloud)
                    assertTrue(DeviceAudio.acquire(reader, other))
                    DeviceAudio.release(reader, other)
                }
            }
        }

        test("reading releases the device audio when it ends") {
            with(it) {
                withOwner { owner, _, _ ->
                    connect(owner, Script())
                    val engine = object : SpeechEngine {
                        var done: () -> Unit = {}
                        var stops = 0
                        override fun authorize(completion: (String?) -> Unit) = completion(null)
                        override fun listen(untilPause: Boolean, onPartial: (String) -> Unit, onFinal: (String) -> Unit, onError: (String) -> Unit) {}
                        override fun speak(text: String, onDone: () -> Unit) { done = onDone }
                        override fun stopSpeaking() {}
                        override fun stop() { stops++ }
                    }
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("agent"), null), reader = engine)
                    vm.state.first { !it.resolving }
                    vm.readAloud("one", "Hello")
                    engine.done()
                    assertNull(vm.state.value.readingAloud)
                    assertEquals(1, engine.stops)
                    vm.readAloud("two", "Again")
                    vm.stopReading()
                    assertEquals(2, engine.stops)
                }
            }
        }

        test("saved defaults update open and future new sessions without becoming overrides") {
            with(it) {
                withOwner { owner, _, _ ->
                    val script = Script()
                    connect(owner, script)
                    val store = store()
                    fun newChat(key: String) = SessionViewModel(owner.sessions, Route.Chat(AgentId("agent"), null)).also { store.put(key, it) }
                    try {
                        val opened = newChat("opened")
                        opened.state.first { it.defaults != null && it.capabilities?.revision == 0L }
                        opened.configure(SessionSettings(approvals = "strict"))
                        owner.config.updateAgent(UpdateAgentParams(AgentId("agent"), model = "new-model", reasoning = "high"))
                        opened.state.first { it.defaults?.reasoning == "high" && it.capabilities?.revision == 1L }
                        assertEquals("new-model", opened.state.value.defaults?.model)
                        assertEquals(SessionSettings(approvals = "strict"), opened.state.value.settings)
                        val future = newChat("future")
                        future.state.first { it.defaults?.reasoning == "high" && !it.resolving }
                        future.send("hello")
                        assertEquals(SessionSettings(), script.sent.receive())
                        future.state.first { !it.sending }
                        val explicit = newChat("explicit")
                        explicit.state.first { it.defaults?.reasoning == "high" && !it.resolving }
                        explicit.configure(SessionSettings(reasoning = "low"))
                        owner.config.updateAgent(UpdateAgentParams(AgentId("agent"), reasoning = "medium"))
                        explicit.state.first { it.defaults?.reasoning == "medium" }
                        assertEquals("low", explicit.state.value.settings.reasoning)
                        explicit.send("hello")
                        assertEquals("low", script.sent.receive().reasoning)
                    } finally { store.clearAndJoin() }
                }
            }
        }

        test("messages wait for permission before reaching a third party provider") {
            with(it) {
                withOwner { owner, _, _ ->
                    val script = Script()
                    connect(owner, script)
                    val prefs = MemoryPreferences()
                    val consent = AiConsent(prefs, required = true)
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("agent"), null), consent)
                    store().put("consent", vm)
                    vm.state.first { it.defaults != null && !it.resolving }
                    vm.send("hello")
                    assertEquals(AiConsentRequest("codex", "hello", false), vm.state.value.aiConsent)
                    vm.answerAiConsent(false)
                    assertEquals("hello", vm.state.value.unsent)
                    assertTrue(script.sent.isEmpty)
                    vm.send("hello")
                    assertNull(vm.state.value.unsent)
                    vm.answerAiConsent(true)
                    script.sent.receive()
                    assertNull(vm.state.value.aiConsent)
                    assertFalse(AiConsent(prefs, required = true).needed("codex"))
                    assertFalse(consent.needed("apple"))
                    assertFalse(AiConsent(MemoryPreferences(), required = false).needed("codex"))
                }
            }
        }

        test("reflection reviews send trimmed notes for both decisions") {
            with(it) {
                withOwner { owner, _, _ ->
                    val script = Script()
                    connect(owner, script)
                    val vm = SessionViewModel(owner.sessions, Route.Chat(AgentId("agent"), SessionId("session")))
                    store().put("review", vm)
                    for (approve in listOf(true, false)) {
                        vm.reviewReflection("proposal", approve, "  wrong date  ")
                        assertEquals(ReviewReflectionParams(AgentId("agent"), SessionId("session"), "proposal", approve, "wrong date"), script.reviews.receive())
                    }
                    vm.reviewReflection("proposal", false, "  ")
                    assertNull(script.reviews.receive().note)
                }
            }
        }

        test("old details read cannot overwrite saved defaults") {
            with(it) {
                withOwner { owner, _, _ ->
                    val script = Script()
                    connect(owner, script)
                    script.holdDetails = true
                    val old = owner.config.loadDetails(AgentId("agent"))
                    script.blocked.receive()
                    owner.config.updateAgent(UpdateAgentParams(AgentId("agent"), reasoning = "high"))
                    script.release.complete(Unit)
                    old.join()
                    assertEquals("high", owner.config.state.value[AgentId("agent")]?.details?.settings?.reasoning)
                }
            }
        }
    }
}
