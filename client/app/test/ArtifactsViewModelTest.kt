@file:OptIn(ExperimentalCoroutinesApi::class)

package kinuvo.app

import kinuvo.protocol.device.DeviceOperations
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import androidx.lifecycle.ViewModelStore
import kinuvo.app.artifacts.*
import kinuvo.app.connection.*
import kinuvo.app.device.*
import kinuvo.app.navigation.*
import kinuvo.client.KinuvoClient
import kinuvo.protocol.*
import kinuvo.protocol.artifact.*
import kinuvo.protocol.capability.*
import kinuvo.protocol.connection.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import kotlin.test.*

val ArtifactsViewModelTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("edits keep the draft when the artifact changes underneath", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val frames = Channel<Frame>(Channel.UNLIMITED)
            var info = ArtifactInfo("a1", "Page", "html", AgentId("main"), SessionId("s1"), 1, 1)
            var content = "<p>a</p>"
            var failSave = false
            val transport = object : FrameConnection {
                override val incoming = frames.receiveAsFlow()
                override suspend fun send(frame: Frame) {
                    val request = frame as Frame.Request
                    val payload = when (request.method) {
                        "connect" -> ProtocolJson.encodeToJsonElement(ConnectResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))
                        DeviceOperations.Presence.name -> buildJsonObject {}
                        ArtifactOperations.List.name -> ProtocolJson.encodeToJsonElement(listOf(info))
                        ArtifactOperations.Get.name -> ProtocolJson.encodeToJsonElement(ArtifactData(info, content))
                        ArtifactOperations.Save.name -> {
                            if (failSave) { frames.send(Frame.Response(request.id, false, error = WireError(WireErrorCode.Internal, "Too big"))); return }
                            val save = ProtocolJson.decodeFromJsonElement<ArtifactSave>(request.params)
                            content = save.content
                            info = info.copy(updated = info.updated + 1)
                            ProtocolJson.encodeToJsonElement(info)
                        }
                        else -> { frames.send(Frame.Response(request.id, false, error = WireError(WireErrorCode.Internal, "Unused in test"))); return }
                    }
                    frames.send(Frame.Response(request.id, true, payload))
                }
                override suspend fun close() { frames.close() }
            }
            val client = KinuvoClient("local:test", "test", connection = { transport }, dispatcher = StandardTestDispatcher(testScheduler))
            val reader = object : DeviceReader {
                override val kinds = emptyList<String>()
                override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                override fun read(requestJson: String, completion: (String) -> Unit) {}
            }
            val server = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
            val store = ViewModelStore()
            try {
                client.connect(); server.open(client, "local:test"); server.config.attach(client)
                val vm = ArtifactsViewModel(Route.Artifacts("a1"), server)
                store.put("artifacts", vm)
                runCurrent()
                assertEquals(content, vm.state.value.open?.content)

                vm.edit()
                vm.change("<p>mine</p>")
                assertTrue(vm.state.value.dirty)
                assertFalse(vm.state.value.stale)

                info = info.copy(updated = 2); content = "<p>agent</p>"
                frames.send(Frame.Event(Api.ArtifactChanged.name, ProtocolJson.encodeToJsonElement(ArtifactChange("a1", info)), 1))
                runCurrent()
                assertEquals("<p>mine</p>", vm.state.value.draft?.text)
                assertTrue(vm.state.value.stale)
                vm.keepMine()
                assertFalse(vm.state.value.stale)

                failSave = true
                vm.save(); runCurrent()
                assertEquals("<p>mine</p>", vm.state.value.draft?.text)
                assertTrue(vm.state.value.errors.isNotEmpty())
                assertFalse(vm.state.value.saving)

                failSave = false
                vm.save(); runCurrent()
                assertNull(vm.state.value.draft)
                assertEquals("<p>mine</p>", content)
                assertEquals("<p>mine</p>", vm.state.value.open?.content)

                vm.edit(); vm.cancel()
                assertNull(vm.state.value.draft)

                vm.saveDesign("""{"artboards":[]}""")
                assertEquals("""{"artboards":[]}""", vm.state.value.open?.content)
                runCurrent()
                assertEquals("""{"artboards":[]}""", content)
                assertEquals(content, vm.state.value.open?.content)
                assertNull(vm.state.value.draft)

                failSave = true
                vm.saveDesign("x"); runCurrent()
                assertTrue(vm.state.value.errors.isNotEmpty())
                assertEquals("""{"artboards":[]}""", vm.state.value.open?.content)
            } finally { store.clear(); server.close(); client.close(); Dispatchers.resetMain() }
        }
    }

    test("a folder lists its files and reads one in chunks", testConfig = TestConfig.testScope(true)) {
        with(testScope) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val frames = Channel<Frame>(Channel.UNLIMITED)
            val info = ArtifactInfo("a1", "App", "html", AgentId("main"), SessionId("s1"), 1, 1, bundle = true)
            val wasm = ByteArray(2500) { it.toByte() }
            val asked = mutableListOf<Long>()
            val transport = object : FrameConnection {
                override val incoming = frames.receiveAsFlow()
                override suspend fun send(frame: Frame) {
                    val request = frame as Frame.Request
                    val payload = when (request.method) {
                        "connect" -> ProtocolJson.encodeToJsonElement(ConnectResult("token", "Server", capabilities = ServerCapabilities("server"), management = true))
                        DeviceOperations.Presence.name -> buildJsonObject {}
                        ArtifactOperations.List.name -> ProtocolJson.encodeToJsonElement(listOf(info))
                        ArtifactOperations.Get.name -> ProtocolJson.encodeToJsonElement(ArtifactData(info, "<p/>"))
                        ArtifactOperations.Files.name -> ProtocolJson.encodeToJsonElement(ArtifactFiles("a1", "index.html", listOf(ArtifactFile("index.html", 4, "text/html", "h"), ArtifactFile("m.wasm", wasm.size.toLong(), "application/wasm", "w"))))
                        ArtifactOperations.ReadFile.name -> {
                            val read = ProtocolJson.decodeFromJsonElement<ArtifactFileRef>(request.params)
                            if (read.path != "m.wasm") { frames.send(Frame.Response(request.id, false, error = WireError(WireErrorCode.Internal, "No file"))); return }
                            asked += read.offset
                            val part = wasm.copyOfRange(read.offset.toInt(), minOf(wasm.size, read.offset.toInt() + 1000))
                            ProtocolJson.encodeToJsonElement(ArtifactFileChunk("m.wasm", read.offset, wasm.size.toLong(), "application/wasm", kotlin.io.encoding.Base64.encode(part)))
                        }
                        else -> { frames.send(Frame.Response(request.id, false, error = WireError(WireErrorCode.Internal, "Unused in test"))); return }
                    }
                    frames.send(Frame.Response(request.id, true, payload))
                }
                override suspend fun close() { frames.close() }
            }
            val client = KinuvoClient("local:test", "test", connection = { transport }, dispatcher = StandardTestDispatcher(testScheduler))
            val reader = object : DeviceReader {
                override val kinds = emptyList<String>()
                override fun authorize(kind: String, completion: (String?) -> Unit) = completion(null)
                override fun read(requestJson: String, completion: (String) -> Unit) {}
            }
            val server = ConnectedServer(Notifications(emptyList()), DeviceAccess(MemoryPreferences(), reader))
            val store = ViewModelStore()
            try {
                client.connect(); server.open(client, "local:test"); server.config.attach(client)
                val vm = ArtifactsViewModel(Route.Artifacts("a1"), server)
                store.put("artifacts", vm)
                runCurrent()
                assertEquals(listOf("index.html", "m.wasm"), vm.state.value.files?.files?.map { it.path })

                var read: ByteArray? = null
                val job = launch { read = vm.readFile("a1", "m.wasm") }
                runCurrent(); job.join()
                assertEquals(wasm.toList(), read?.toList())
                assertEquals(listOf(0L, 1000L, 2000L), asked)

                var missing: ByteArray? = byteArrayOf(1)
                launch { missing = vm.readFile("a1", "nope.js") }
                runCurrent()
                assertNull(missing)
            } finally { store.clear(); server.close(); client.close(); Dispatchers.resetMain() }
        }
    }
}
