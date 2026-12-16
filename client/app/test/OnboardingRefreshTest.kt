@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.provider.ProviderOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import androidx.lifecycle.ViewModelStore
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.onboarding.OnboardingViewModel
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

private class OnboardingRefreshTestFixture {
    fun models(vararg ids: String) = ModelsCatalog(listOf(
        ProviderModels("codex", "Codex", ids.map { ModelInfo(it) }),
        ProviderModels("openai", "OpenAI", listOf(ModelInfo("api"))),
    ))

    inner class Fixture {
        val frames = Channel<ServerEvent>(Channel.UNLIMITED)
        var catalog = models("first", "second")
        var accounts = listOf(ProviderInfo("codex", "Codex", account = ProviderAccount(false)))
        var refreshes = 0
        var holdModels = false
        val pending = mutableListOf<ScriptRequest>()
        lateinit var vm: OnboardingViewModel
    }

    suspend fun TestScope.withOnboarding(block: suspend Fixture.() -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val f = Fixture()
        val transport = object : ScriptRuntime(f.frames) {
            override suspend fun handle(request: ScriptRequest) {
                val payload = when (request.method) {
                    "bootstrap" -> ProtocolJson.encodeToJsonElement(bootstrapResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))
                    DeviceOperations.Presence.name -> buildJsonObject {}
                    ProviderOperations.List.name -> ProtocolJson.encodeToJsonElement(f.accounts)
                    ProviderOperations.Models.name -> {
                        assertTrue(ProtocolJson.decodeFromJsonElement<ModelsParams>(request.params).refresh)
                        f.refreshes++
                        if (f.holdModels) { f.pending += request; return }
                        ProtocolJson.encodeToJsonElement(f.catalog)
                    }
                    else -> { request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unused in test"))); return }
                }
                request.complete(Outcome.Ok(payload))
            }
            override suspend fun close() { f.frames.close() }
        }
        val client = KinuvoClient("local:test", "test", transport = DirectTransport(transport, "", backgroundScoped = true, dispatcher = StandardTestDispatcher(testScheduler)), dispatcher = StandardTestDispatcher(testScheduler))
        val reader = object : DeviceReader {
            override val kinds = emptyList<String>()
            override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
            override fun read(requestJson: String, completion: (String) -> Unit) {}
        }
        val server = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
        val store = ViewModelStore()
        try {
            client.connect(); server.open(client, "local:test"); server.config.attach(client)
            f.vm = OnboardingViewModel(server.config)
            store.put("onboarding", f.vm)
            runCurrent()
            f.block()
        } finally { store.clearAndJoin(); server.close(); client.close(); runCurrent(); Dispatchers.resetMain() }
    }
}

val OnboardingRefreshTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { OnboardingRefreshTestFixture() } asContextForEach {
        test("selection refreshes models and keeps only valid choices", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    withOnboarding {
                        vm.selectProvider("codex")
                        runCurrent()
                        assertEquals("first", vm.state.value.model)
                        assertEquals(1, refreshes)
                        vm.selectProvider("codex")
                        vm.edit { it.copy(model = "second") }
                        runCurrent()
                        assertEquals("second", vm.state.value.model)
                        catalog = models("replacement")
                        vm.selectProvider("codex")
                        runCurrent()
                        assertEquals("replacement", vm.state.value.model)
                        assertFalse(vm.state.value.busy)
                    }
                }
            }
        }

        test("switching provider cancels pending selection", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    withOnboarding {
                        holdModels = true
                        vm.selectProvider("codex")
                        runCurrent()
                        vm.selectProvider("openai")
                        runCurrent()
                        for (request in pending.toList()) request.complete(Outcome.Ok(ProtocolJson.encodeToJsonElement(catalog)))
                        runCurrent()
                        assertEquals("openai", vm.state.value.provider)
                        assertEquals("api", vm.state.value.model)
                        assertFalse(vm.state.value.busy)
                    }
                }
            }
        }

        test("pushed sign in clears device code and loads models", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    withOnboarding {
                        vm.edit { it.copy(provider = "codex", model = "obsolete", deviceCode = DeviceCode("https://example.com", "code", 100)) }
                        accounts = listOf(ProviderInfo("codex", "Codex", account = ProviderAccount(true)))
                        frames.send(ServerEvent(ProviderOperations.ProvidersChanged.name, ProtocolJson.encodeToJsonElement(accounts)))
                        runCurrent()
                        assertNull(vm.state.value.deviceCode)
                        assertEquals("first", vm.state.value.model)
                        assertEquals(1, refreshes)
                        frames.send(ServerEvent(ProviderOperations.ProvidersChanged.name, ProtocolJson.encodeToJsonElement(accounts)))
                        runCurrent()
                        assertEquals(1, refreshes)
                    }
                }
            }
        }
    }
}
