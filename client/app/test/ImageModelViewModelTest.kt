@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.provider.ProviderOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import androidx.lifecycle.viewModelScope
import androidx.lifecycle.ViewModelStore
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.navigation.*
import kinuvo.app.settings.SettingsViewModel
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.client.DirectTransport
import kinuvo.protocol.runtime.Outcome
import kinuvo.protocol.runtime.ServerEvent
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.model.*
import kinuvo.protocol.agent.AgentId
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

val ImageModelViewModelTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("loads saves and clears server image model", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val frames = Channel<ServerEvent>(Channel.UNLIMITED)
            val ref = ProviderModelRef("openai", "gpt-image-1")
            var saved: ProviderModelRef? = ref
            val transport = object : ScriptRuntime(frames) {
                override suspend fun handle(request: ScriptRequest) {
                    val payload = when (request.method) {
                        "bootstrap" -> ProtocolJson.encodeToJsonElement(bootstrapResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))
                        DeviceOperations.Presence.name -> buildJsonObject {}
                        ProviderOperations.Models.name -> ProtocolJson.encodeToJsonElement(ModelsCatalog(listOf(ProviderModels("openai", "OpenAI", listOf(ModelInfo(ref.model, output = listOf("image")))))))
                        ProviderOperations.List.name -> JsonArray(emptyList())
                        ProviderOperations.ImageModel.name -> ProtocolJson.encodeToJsonElement(saved)
                        ProviderOperations.SaveImageModel.name -> { saved = ProtocolJson.decodeFromJsonElement(request.params); ProtocolJson.encodeToJsonElement(saved) }
                        else -> { request.complete(Outcome.Failed(WireError(WireErrorCode.Internal, "Unused in test"))); return }
                    }
                    request.complete(Outcome.Ok(payload))
                }
                override suspend fun close() { frames.close() }
            }
            val client = KinuvoClient("local:test", "test", transport = DirectTransport(transport, "", backgroundScoped = true, dispatcher = StandardTestDispatcher(testScheduler)), dispatcher = StandardTestDispatcher(testScheduler))
            val reader = object : DeviceReader {
                override val kinds = emptyList<String>()
                override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                override fun read(requestJson: String, completion: (String) -> Unit) {}
            }
            val server = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
            val store = ViewModelStore()
            var viewModelJob: Job? = null
            try {
                client.connect(); server.open(client, "local:test"); server.config.attach(client)
                val vm = SettingsViewModel(server.routines, server.config, AppSchemeBrowser {}, Route.Settings(AgentId("agent"), SettingsSection.Images))
                store.put("settings", vm)
                viewModelJob = vm.viewModelScope.coroutineContext.job
                runCurrent()
                assertEquals(ref, vm.state.value.imageModel)
                vm.saveImageModel(null).join()
                assertNull(saved)
                assertNull(vm.state.value.imageModel)
                vm.saveImageModel(ref).join()
                assertEquals(ref, saved)
                assertTrue(vm.state.value.saved)
                vm.saveImageModel(ProviderModelRef("openai", "text-only")).join()
                assertEquals(ref, saved)
                assertTrue(vm.state.value.errors.isNotEmpty())
            } finally {
                val serverJob = server.scope.coroutineContext.job
                store.clear(); server.close(); client.close()
                viewModelJob?.join(); serverJob.join()
                Dispatchers.resetMain()
            }
        }
    }
}
