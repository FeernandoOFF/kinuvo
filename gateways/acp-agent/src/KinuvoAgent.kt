@file:OptIn(com.agentclientprotocol.annotations.UnstableApi::class)

package kinuvo.gateways.acp

import kinuvo.protocol.approval.InteractionId
import com.agentclientprotocol.agent.v2.*
import com.agentclientprotocol.client.v2.ClientInfo
import com.agentclientprotocol.model.ElicitationScope
import com.agentclientprotocol.model.Implementation
import com.agentclientprotocol.model.SessionId
import com.agentclientprotocol.model.MessageId
import com.agentclientprotocol.model.ToolCallId as AcpToolCallId
import com.agentclientprotocol.model.PermissionOptionId
import com.agentclientprotocol.model.v2.*
import com.agentclientprotocol.protocol.jsonRpcInvalidParams
import com.agentclientprotocol.rpc.ACPJson
import kinuvo.harness.ExecutionDispatch
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.approval.QuestionKind
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.session.SendParams
import kinuvo.protocol.execution.ExecutionPhase
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId as KinuvoSessionId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** One selected native Agent; only Sessions created by this connection are reachable. */
class KinuvoAgent(private val dispatch: ExecutionDispatch, private val agentId: AgentId, private val awaitPoll: suspend () -> Unit = { delay(100) }) : AgentSupport {
    override suspend fun initialize(clientInfo: ClientInfo) = com.agentclientprotocol.agent.v2.AgentInfo(Implementation("kinuvo", "0.1"))

    override suspend fun createSession(parameters: SessionCreationParameters, client: ClientOperations): AgentSession {
        require(parameters.mcpServers.isEmpty() && parameters.additionalDirectories.isEmpty()) { "Client MCP servers and additional directories are unsupported" }
        return NativeSession(dispatch.create(agentId).id.value, client)
    }

    private inner class NativeSession(private val id: String, private val client: ClientOperations) : AgentSession {
        override val sessionId = SessionId(id)
        @Volatile private var cancelled = false
        private val commands = Mutex()
        override suspend fun cancel() = commands.withLock { cancelled = true; dispatch.stop(KinuvoSessionId(id)) }
        override fun prompt(content: List<ContentBlock>, _meta: JsonElement?): Flow<SessionUpdate> {
            if (content.isEmpty() || content.any { it !is ContentBlock.Text }) jsonRpcInvalidParams("Only text prompts are supported")
            cancelled = false
            return flow {
                val previous = dispatch.snapshot(agentId, KinuvoSessionId(id)).messages.associateBy { it.id }.toMutableMap()
                commands.withLock {
                    if (!cancelled) dispatch.send(SendParams(agentId, KinuvoSessionId(id), content.filterIsInstance<ContentBlock.Text>().joinToString("\n") { it.text }))
                }
                emit(SessionUpdate.StateUpdate(StateUpdate.Running()))
                val inFlight = ConcurrentHashMap.newKeySet<InteractionId>()
                val answers = ConcurrentHashMap<InteractionId, InteractionAnswer>()
                val failures = ConcurrentHashMap<InteractionId, Int>()
                val deliveredAt = ConcurrentHashMap<InteractionId, Long>()
                val clock = AtomicLong()
                coroutineScope {
                    while (true) {
                        val seen = clock.incrementAndGet()
                        val snapshot = dispatch.snapshot(agentId, KinuvoSessionId(id))
                        for (message in snapshot.messages) {
                            if (previous.put(message.id, message) == message) continue
                            val blocks = MaybeUndefined.Value(listOf(ContentBlock.Text(message.text)))
                            emit(when (message.role) {
                                "user" -> SessionUpdate.UserMessage(UserMessage(MessageId(message.id), blocks))
                                "reasoning" -> SessionUpdate.AgentThought(AgentThought(MessageId(message.id), blocks))
                                "tool" -> {
                                    val entry = message.payload?.let { ProtocolJson.decodeFromJsonElement(SessionEntry.serializer(), it) }
                                    when (entry) {
                                        is SessionEntry.ToolCall -> SessionUpdate.ToolCallUpdate(ToolCallUpdate(AcpToolCallId(entry.id.value), title = MaybeUndefined.Value(entry.name), status = MaybeUndefined.Value(ToolCallStatus.InProgress), rawInput = MaybeUndefined.Value(JsonPrimitive(entry.args))))
                                        is SessionEntry.ToolResult -> SessionUpdate.ToolCallUpdate(ToolCallUpdate(AcpToolCallId(entry.id.value), status = MaybeUndefined.Value(if (entry.isError) ToolCallStatus.Failed else ToolCallStatus.Completed), rawOutput = MaybeUndefined.Value(JsonPrimitive(entry.output))))
                                        else -> error("Unexpected native tool entry")
                                    }
                                }
                                else -> SessionUpdate.AgentMessage(AgentMessage(MessageId(message.id), blocks))
                            })
                        }
                        when (snapshot.phase) {
                            ExecutionPhase.RequiresAction -> emit(SessionUpdate.StateUpdate(StateUpdate.RequiresAction()))
                            ExecutionPhase.Running -> emit(SessionUpdate.StateUpdate(StateUpdate.Running()))
                            ExecutionPhase.Lost -> error("Connection to native execution was lost")
                            ExecutionPhase.Idle -> {
                                emit(SessionUpdate.StateUpdate(StateUpdate.Idle(stopReason = if (cancelled) StopReason.Cancelled else StopReason.EndTurn)))
                                break
                            }
                        }
                        for (request in snapshot.pending) {
                            if (request.id in snapshot.staged || (deliveredAt[request.id] ?: 0) >= seen || !inFlight.add(request.id)) continue
                            launch {
                                try {
                                    val answer = answers[request.id] ?: when (request) {
                                        is PendingInteraction.HarnessApproval -> approve(request)
                                        is PendingInteraction.Questions -> answerQuestions(request)
                                        is PendingInteraction.Connect -> InteractionAnswer.Connect(false)
                                        else -> InteractionAnswer.Harness(JsonNull)
                                    }.also { answers[request.id] = it }
                                    val delivered = try { dispatch.answer(RespondParams(KinuvoSessionId(id), request.id, answer)) }
                                    catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { false }
                                    val settled = delivered || dispatch.snapshot(agentId, KinuvoSessionId(id)).let { s -> s.pending.none { it.id == request.id } || request.id in s.staged }
                                    if (settled) {
                                        failures.remove(request.id)
                                        deliveredAt[request.id] = clock.incrementAndGet()
                                    } else if (failures.merge(request.id, 1, Int::plus)!! >= MAX_ANSWER_ATTEMPTS) abandon(request.id)
                                } finally { inFlight.remove(request.id) }
                            }
                        }
                        awaitPoll()
                    }
                    coroutineContext.cancelChildren()
                }
            }
        }

        private suspend fun abandon(request: InteractionId) {
            val snapshot = dispatch.snapshot(agentId, KinuvoSessionId(id))
            if (snapshot.pending.none { it.id == request } || request in snapshot.staged) return
            // Rechecked under [commands] so a cancel() during the snapshot wins and the prompt ends as cancelled.
            commands.withLock {
                if (cancelled) return
                try { dispatch.stop(KinuvoSessionId(id)) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) {}
            }
            error("Could not deliver the answer to ${request.value}")
        }

        private suspend fun approve(request: PendingInteraction.HarnessApproval): InteractionAnswer {
            val options = request.options.map {
                PermissionOption(PermissionOptionId(it.id), it.label, ACPJson.decodeFromJsonElement(PermissionOptionKind.serializer(), JsonPrimitive(it.kind)))
            }
            val response = client.requestPermission("Kinuvo Approval", options, description = listOfNotNull(request.title, request.description).joinToString(": "))
            val outcome = ACPJson.encodeToJsonElement(RequestPermissionResponse.serializer(), response).jsonObject["outcome"] as? JsonObject
            val option = outcome?.takeIf { it["outcome"]?.jsonPrimitive?.content == "selected" }?.get("optionId")
            return InteractionAnswer.Harness(option?.let { buildJsonObject { put("optionId", it) } } ?: JsonNull)
        }

        private suspend fun answerQuestions(asked: PendingInteraction.Questions): InteractionAnswer {
            val schema = buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject { asked.questions.forEach { q -> put(q.id, buildJsonObject {
                    put("title", q.label)
                    if (q.kind == QuestionKind.Multi) {
                        put("type", "array")
                        put("items", buildJsonObject {
                            put("type", "string")
                            if (q.options.isNotEmpty()) put("enum", JsonArray(q.options.map(::JsonPrimitive)))
                        })
                        put("uniqueItems", true)
                    } else {
                        put("type", "string")
                        if (q.options.isNotEmpty()) put("enum", JsonArray(q.options.map(::JsonPrimitive)))
                    }
                }) } })
                put("required", JsonArray(asked.questions.filter { it.required }.map { JsonPrimitive(it.id) }))
            }
            val mode = ElicitationMode.Form(ElicitationScope.Session(sessionId), ACPJson.decodeFromJsonElement(ElicitationSchema.serializer(), schema))
            val response = client.createElicitation(asked.title ?: "Kinuvo questions", mode)
            val raw = ACPJson.encodeToJsonElement(CreateElicitationResponse.serializer(), response).jsonObject
            val answers = if (raw["action"]?.jsonPrimitive?.content == "accept") raw["content"]?.jsonObject?.mapValues { (_, value) ->
                (value as? JsonArray ?: JsonArray(listOf(value))).map { (it as? JsonPrimitive)?.content.orEmpty() }
            } else null
            return InteractionAnswer.Questions(answers)
        }
    }
}

private const val MAX_ANSWER_ATTEMPTS = 3
