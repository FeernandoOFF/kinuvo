@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)
package kinuvo.harness.acp

import com.agentclientprotocol.client.v2.*
import com.agentclientprotocol.model.v2.*
import com.agentclientprotocol.rpc.RequestId
import kinuvo.harness.*
import kinuvo.protocol.*
import kinuvo.protocol.approval.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.serialization.json.*
import kinuvo.sources.Sources
import java.io.IOException

class AcpExecutionFactory(private val sources: Sources, private val probeTimeoutMillis: Long = 15_000, private val launcher: AcpLauncher = DefaultAcpLauncher,
    private val persistAttachment: suspend (ExecutionState, AttachmentData) -> Attachment = { _, _ -> error("Output attachment persistence is unavailable") },
    private val policy: HarnessPolicy,
) : ExecutionFactory {
    // ACP permission requests do not cover reads, remembered permissions, or arbitrary native tools.
    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates.Unproven

    override fun locate(binary: String) = locateOnPath(binary)

    override suspend fun install(argv: List<String>, timeoutMillis: Long) = runInstall(argv, timeoutMillis, sources.dispatchers.io)

    override suspend fun discover(config: HarnessConnection, cwd: String): List<HarnessConfigOption>? {
        val acp = config.connection as? ExecutionConnection.Acp ?: return null
        val scope = CoroutineScope(SupervisorJob() + sources.dispatchers.default)
        return try {
            withTimeoutOrNull(probeTimeoutMillis * 2) {
                val connection = AcpConnection.open(scope, acp, object : ElicitationHandler {
                    override suspend fun createElicitation(request: CreateElicitationRequest) = CreateElicitationResponse(ElicitationAction.Decline)
                }, {}, cwd = cwd, launcher = launcher, io = sources.dispatchers.io)
                try { harnessOptions(if (connection.servesOptions) connection.sessionOptions(cwd) else connection.setupResult(cwd)) }
                finally { connection.close() }
            }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { null }
        finally { scope.cancel() }
    }

    override suspend fun probe(config: HarnessConnection): ExecutionProbe {
        val acp = config.connection as? ExecutionConnection.Acp ?: return ExecutionProbe(ExecutionReadiness(true, false, "Remote adapter unavailable", "unsupported"))
        val scope = CoroutineScope(SupervisorJob() + sources.dispatchers.default)
        return try {
            withTimeoutOrNull(probeTimeoutMillis) {
                val connection = AcpConnection.open(scope, acp, object : ElicitationHandler {
                    override suspend fun createElicitation(request: CreateElicitationRequest) = CreateElicitationResponse(ElicitationAction.Decline)
                }, {}, launcher = launcher, io = sources.dispatchers.io)
                try {
                    val info = connection.client.agentInfo.await()
                    val auth = if (info.capabilities.auth?.status == true) connection.client.authStatus().authenticated else null
                    ExecutionProbe(ExecutionReadiness(true, auth != false, if (auth == false) "Sign in with the external harness" else null, if (auth == false) "needs_sign_in" else null), info.implementation.title ?: info.implementation.name, info.implementation.version, auth,
                        JsonArray(info.authMethods.map { ProtocolJson.encodeToJsonElement(AuthMethod.serializer(), it) }))
                } finally { connection.close() }
            } ?: ExecutionProbe(ExecutionReadiness(true, false, "ACP negotiation timed out", "unavailable"))
        } catch (e: CancellationException) { throw e }
        catch (e: IOException) { ExecutionProbe(ExecutionReadiness(true, false, "Command could not be started", "not_found")) }
        catch (e: Exception) { ExecutionProbe(ExecutionReadiness(true, false, "ACP negotiation failed", "incompatible")) }
        finally { scope.cancel() }
    }

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
        val acp = config.connection as? ExecutionConnection.Acp ?: error("Remote execution is not installed")
        val requests = AcpRequests(broker)
        val kind = MutableStateFlow<RunKind?>(null)
        val reducer = AcpReducer(state) { persistAttachment(state, it) }
        val connection = AcpConnection.open(scope, acp, object : ElicitationHandler {
            override suspend fun createElicitation(request: CreateElicitationRequest): CreateElicitationResponse {
                val prompt = decodePrompt(sources.ids.next(), AcpRequestKind.Question, ProtocolJson.encodeToJsonElement(CreateElicitationRequest.serializer(), request))
                val answer = requests.ask(prompt)
                return ProtocolJson.decodeFromJsonElement(CreateElicitationResponse.serializer(), prompt.encodeAnswer(answer))
            }
        }, { reducer.lost(broker::lost) }, cwd = registration.cwd, launcher = launcher, io = sources.dispatchers.io)
        try {
            val operations = object : ClientSessionOperations {
                override suspend fun requestPermission(request: RequestPermissionRequest) = permission(request, registration, state, requests, reducer, kind.value)
            }
            val previous = state.snapshot().externalSessionId
            val session = if (connection.supportsMcp()) null else if (previous == null) connection.newSession(requireNotNull(registration.cwd), operations)
                else connection.resumeSession(previous, requireNotNull(registration.cwd), operations)
            session?.let { state.reference(it.sessionId.toString()) }
            val info = connection.client.agentInfo.await()
            val adapter = AcpSession(session, previous, requireNotNull(registration.cwd), operations, connection, state, broker, reducer, requests::cancel, ExecutionCapabilities(
                resume = connection.supportsResume(), cancel = true, questions = true, approvals = true,
                supportedMimeTypes = info.capabilities.session?.prompt.supportedMimeTypes(), options = session?.configOptions?.harnessOptions().orEmpty().map { if (previous == null) it else it.copy(current = null) }), acceptsMcp = connection.supportsMcp())
            val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try { adapter.collect() }
                finally { withContext(NonCancellable) { try { reducer.lost(broker::lost) } finally { connection.close() } } }
            }
            return object : ExecutionSession by adapter {
                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance {
                    kind.value = input.kind
                    return adapter.prompt(input)
                }
                override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance {
                    kind.value = input.kind
                    return adapter.submit(input, steering)
                }
                override suspend fun close() { collecting.cancelAndJoin(); connection.close() }
            }
        } catch(e: Throwable) { reducer.lost(broker::lost); connection.close(); throw e }
    }

    /** The same connection as [open], reporting to the binding's lane; kept as its own body so the legacy path stays as it was. */
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
        val state = binding.state
        val broker = binding.broker
        val scope = binding.scope
        val acp = config.connection as? ExecutionConnection.Acp ?: error("Remote execution is not installed")
        val lane = AcpLane(binding.events).also { it.start(scope) }
        val requests = AcpRequests(broker)
        val context = PromptContext()
        val reducer = AcpReducer(state, lane) { persistAttachment(state, it) }
        val connection = try { AcpConnection.open(scope, acp, object : ElicitationHandler {
            override suspend fun createElicitation(request: CreateElicitationRequest): CreateElicitationResponse {
                val prompt = decodePrompt(sources.ids.next(), AcpRequestKind.Question, ProtocolJson.encodeToJsonElement(CreateElicitationRequest.serializer(), request))
                val answer = requests.ask(prompt)
                return ProtocolJson.decodeFromJsonElement(CreateElicitationResponse.serializer(), prompt.encodeAnswer(answer))
            }
        }, { reducer.lost(broker::lost) }, cwd = registration.cwd, launcher = launcher, io = sources.dispatchers.io, onPromptSent = context::sent) } catch (e: Throwable) { lane.close(); throw e }
        try {
            val operations = object : ClientSessionOperations {
                override suspend fun requestPermission(request: RequestPermissionRequest) = permission(request, registration, state, requests, reducer, context.kind)
            }
            val previous = state.snapshot().externalSessionId
            val session = if (connection.supportsMcp()) null else if (previous == null) connection.newSession(requireNotNull(registration.cwd), operations)
                else connection.resumeSession(previous, requireNotNull(registration.cwd), operations)
            session?.let { state.reference(it.sessionId.toString()) }
            val info = connection.client.agentInfo.await()
            val adapter = AcpSession(session, previous, requireNotNull(registration.cwd), operations, connection, state, broker, reducer, requests::cancel, ExecutionCapabilities(
                resume = connection.supportsResume(), cancel = true, questions = true, approvals = true,
                supportedMimeTypes = info.capabilities.session?.prompt.supportedMimeTypes(), options = session?.configOptions?.harnessOptions().orEmpty().map { if (previous == null) it else it.copy(current = null) }), acceptsMcp = connection.supportsMcp(),
                dispatched = { context.dispatch(it.kind) })
            val collecting = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try { adapter.collect() }
                finally { withContext(NonCancellable) { try { reducer.lost(broker::lost) } finally { connection.close() } } }
            }
            return object : ExecutionSession by adapter {
                override suspend fun close() { try { collecting.cancelAndJoin(); connection.close() } finally { lane.close() } }
            }
        } catch(e: Throwable) { try { connection.close(); reducer.lost(broker::lost) } finally { lane.finish() }; throw e }
    }

    /** Answers [request] by the kernel's policy: allowed once, rejected once, or asked of the user. */
    private suspend fun permission(request: RequestPermissionRequest, registration: AgentRegistration, state: ExecutionState, requests: AcpRequests, reducer: AcpReducer, kind: RunKind?): RequestPermissionResponse {
        val raw = ProtocolJson.encodeToJsonElement(RequestPermissionRequest.serializer(), request)
        val prompt = decodePrompt(sources.ids.next(), AcpRequestKind.Approval, raw, request.options.map {
            ExternalApprovalOption(it.optionId.toString(), it.name, ProtocolJson.encodeToJsonElement(PermissionOptionKind.serializer(), it.kind).jsonPrimitive.content)
        })
        fun choose(option: PermissionOption?) = option?.let { buildJsonObject { put("optionId", it.optionId.toString()) } } ?: JsonNull
        val active = state.snapshot().phase in setOf(ExecutionPhase.Running, ExecutionPhase.RequiresAction)
        val verdict = policy.decide(registration, state.sessionId, kind ?: RunKind.Chat(), harnessCall(raw.jsonObject, prompt, reported(raw.jsonObject, reducer)))
        val allow = request.options.firstOrNull { it.kind == PermissionOptionKind.AllowOnce }
        val answer = when {
            verdict is HarnessVerdict.Deny -> {
                state.boundSink().commit(listOf(SessionEntry.Notice("harness-call-denied:${sources.ids.next()}", "harness_call_denied", "Refused a tool call: ${verdict.reason}")))
                choose(request.options.firstOrNull { it.kind == PermissionOptionKind.RejectOnce })
            }
            verdict == HarnessVerdict.Allow && allow != null && active && kind != null -> choose(allow)
            else -> requests.ask(prompt)
        }
        return ProtocolJson.decodeFromJsonElement(RequestPermissionResponse.serializer(), prompt.encodeAnswer(answer))
    }

    private suspend fun reported(request: JsonObject, reducer: AcpReducer): JsonObject? {
        val call = ((request["subject"] as? JsonObject)?.get("toolCall") ?: request["toolCall"]) as? JsonObject
        return (call?.get("toolCallId") as? JsonPrimitive)?.contentOrNull?.let { reducer.reported(it) }
    }
}

private class PromptContext {
    private data class Context(val generation: Long = 0, val kind: RunKind? = null, val prior: RunKind? = null, val request: RequestId? = null)
    private val current = MutableStateFlow(Context())
    val kind get() = current.value.kind

    fun dispatch(kind: RunKind) {
        current.update { Context(it.generation + 1, kind, it.kind) }
    }

    fun sent(id: RequestId): () -> Unit {
        val sent = current.updateAndGet {
            if (it.request == null) it.copy(request = id) else Context(it.generation + 1, request = id)
        }
        return {
            current.compareAndSet(sent, sent.copy(kind = sent.prior))
            Unit
        }
    }
}
