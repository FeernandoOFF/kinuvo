package kinuvo.app

import kinuvo.protocol.usage.Usage
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.RequestType
import kinuvo.client.DirectTransport
import kinuvo.client.DisconnectedException
import kinuvo.client.SdkTransport
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.connection.*
import kinuvo.protocol.device.DeviceOperations
import kinuvo.protocol.operation.Capability
import kinuvo.protocol.operation.OperationDescriptor
import kinuvo.protocol.device.DeviceToolsParams
import kinuvo.protocol.runtime.*
import kinuvo.sources.Sources
import kinuvo.sources.system
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

internal class ScriptRequest(val method: String, val params: JsonElement) {
    val result = CompletableDeferred<Outcome<JsonElement>>()
    fun complete(outcome: Outcome<JsonElement>) { result.complete(outcome) }
}

/** Scripted operation results and events, without a network listener. */
internal abstract class ScriptRuntime(val frames: Channel<ServerEvent> = Channel(Channel.UNLIMITED)) : OperationRuntime, BootstrapRuntime {
    override val epoch = "test"
    override val catalog get() = emptyList<OperationDescriptor>()
    private var disconnected = CompletableDeferred<Unit>()
    val toolRegistrations = mutableListOf<DeviceToolsParams>()
    abstract suspend fun handle(request: ScriptRequest)
    open suspend fun close() { frames.close() }
    override suspend fun capabilities(credential: Credential) = setOf(Capability.Device, Capability.Management)
    override suspend fun bootstrap(params: BootstrapParams, credential: Credential?, peer: String?): Outcome<BootstrapResult> {
        val request = BrowserSessionParams(params.device, token = credential?.value, pairingCode = params.pairingCode, timeZone = params.timeZone)
        return when (val result = invoke(Bootstrap.name, ProtocolJson.encodeToJsonElement(Bootstrap.params, request), credential ?: Credential(""))) {
            is Outcome.Failed -> result
            is Outcome.Ok -> Outcome.Ok(ProtocolJson.decodeFromJsonElement(Bootstrap.result, result.value))
        }
    }
    override suspend fun describe(credential: Credential, catalogMajor: Int): Outcome<ConnectionDescription> = error("Unused in test")
    override suspend fun invoke(operation: String, params: JsonElement, credential: Credential): Outcome<JsonElement> {
        if (operation == DeviceOperations.Tools.name) {
            toolRegistrations += ProtocolJson.decodeFromJsonElement(DeviceOperations.Tools.params, params)
            return Outcome.Ok(JsonObject(emptyMap()))
        }
        val request = ScriptRequest(operation, params)
        val ended = disconnected
        handle(request)
        return select {
            request.result.onAwait { it }
            ended.onAwait { throw DisconnectedException() }
        }
    }
    override suspend fun open(operation: String, params: JsonElement, credential: Credential): Outcome<Flow<ViewUpdate>> = error("Unused in test")
    override suspend fun events(names: Set<String>, credential: Credential, stream: String) = Outcome.Ok(frames.receiveAsFlow())
    override suspend fun attach(credential: Credential, stream: String): Attachment {
        val ended = CompletableDeferred<Unit>().also { disconnected = it }
        return Attachment { ended.complete(Unit); close() }
    }
    override suspend fun awaitInvalid(credential: Credential): Unit = awaitCancellation()
}

internal fun scriptTransport(dispatcher: CoroutineDispatcher = Sources.system().dispatchers.default, open: suspend () -> ScriptRuntime): SdkTransport {
    val runtime = object : OperationRuntime, BootstrapRuntime {
        lateinit var current: ScriptRuntime
        var attached = false
        override val epoch get() = current.epoch
        override val catalog get() = current.catalog
        override suspend fun bootstrap(params: BootstrapParams, credential: Credential?, peer: String?): Outcome<BootstrapResult> {
            current = open()
            return current.bootstrap(params, credential, peer)
        }
        override suspend fun describe(credential: Credential, catalogMajor: Int) = current.describe(credential, catalogMajor)
        override suspend fun capabilities(credential: Credential) = current.capabilities(credential)
        override suspend fun invoke(operation: String, params: JsonElement, credential: Credential) = current.invoke(operation, params, credential)
        override suspend fun open(operation: String, params: JsonElement, credential: Credential) = current.open(operation, params, credential)
        override suspend fun events(names: Set<String>, credential: Credential, stream: String) = current.events(names, credential, stream)
        override suspend fun attach(credential: Credential, stream: String): Attachment {
            if (attached) current = open()
            attached = true
            return current.attach(credential, stream)
        }
        override suspend fun awaitInvalid(credential: Credential) = current.awaitInvalid(credential)
    }
    return DirectTransport(runtime, "token", backgroundScoped = true, dispatcher = dispatcher)
}

internal object Bootstrap : RequestType<BrowserSessionParams, BootstrapResult> {
    override val name = "bootstrap"
    override val params = BrowserSessionParams.serializer()
    override val result = BootstrapResult.serializer()
}

internal fun bootstrapResult(token: String, serverName: String, capabilities: ServerCapabilities,
    management: Boolean, usage: Usage? = null, deviceId: String? = null) = BootstrapResult(token,
    ConnectionDescription(operations = emptyList(), events = emptyList(),
        granted = if (management) setOf(Capability.Device, Capability.Management) else setOf(Capability.Device),
        serverName = serverName, capabilities = capabilities, usage = usage, deviceId = deviceId))
