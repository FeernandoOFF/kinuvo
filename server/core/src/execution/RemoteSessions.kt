package kinuvo.server.execution

import arrow.core.raise.Raise
import arrow.core.raise.context.raise
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentInfo
import kinuvo.protocol.execution.ExecutionError
import kinuvo.protocol.execution.ExecutionKind
import kinuvo.protocol.execution.RemoteSessionDelta
import kinuvo.protocol.execution.RemoteAnswerParams
import kinuvo.protocol.execution.RemoteReceipt
import kinuvo.protocol.execution.RemoteReceiptParams
import kinuvo.protocol.execution.PolicyCeiling
import kinuvo.protocol.execution.RemoteCreateParams
import kinuvo.protocol.execution.RemoteSendParams
import kinuvo.protocol.execution.RemotePolicyParams
import kinuvo.protocol.execution.RemotePolicyConfirmation
import kinuvo.protocol.runtime.ViewUpdate
import kinuvo.protocol.session.*
import kinuvo.server.SessionLog
import kinuvo.server.ServerException
import kinuvo.server.forCaller
import kinuvo.server.throwing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

class RemoteSessions internal constructor(
    private val links: RemoteLinks,
    private val agents: suspend () -> List<AgentInfo>,
    private val dispatch: AgentExecution,
    private val log: SessionLog,
    private val receipts: SubmissionReceipts,
    private val install: suspend (AgentId, SessionId, PolicyCeiling) -> Unit,
    private val policy: suspend (RemotePolicyParams) -> RemotePolicyConfirmation,
) {
    context(_: Raise<ExecutionError>)
    suspend fun confirm(token: String, params: RemotePolicyParams): RemotePolicyConfirmation = execute {
        authorize(token, params.agentId, params.sessionId)
        policy(params)
    }

    context(_: Raise<ExecutionError>)
    suspend fun available(token: String): List<AgentInfo> {
        val exposed = links.exposure(token) ?: raise(ExecutionError.AccessRevoked)
        return agents().filter { it.id in exposed && it.executionKind != ExecutionKind.Remote }
    }

    context(_: Raise<ExecutionError>)
    suspend fun authorize(token: String, agent: AgentId, session: SessionId? = null) {
        if (available(token).none { it.id == agent }) raise(ExecutionError.NotExposed)
        if (session != null && !links.owns(token, agent, session)) raise(ExecutionError.NotGranted)
    }

    context(_: Raise<ExecutionError>)
    suspend fun create(token: String, params: RemoteCreateParams): SessionInfo = execute {
        val agent = params.agentId
        require(confirm(token, RemotePolicyParams(agent, params.ceiling)).enforced) { "Remote Policy ceiling is unconfirmed" }
        throwing { dispatch.open(agent) { info ->
            authorize(token, agent)
            links.claim(token, agent, info.id)
            install(agent, info.id, params.ceiling)
        } }
    }

    context(_: Raise<ExecutionError>)
    suspend fun send(token: String, request: RemoteSendParams): SendResult = execute {
        val params = request.input
        val session = params.sessionId ?: raise(ExecutionError.Invalid("Select a grant-created Session"))
        require(!params.submissionId.isNullOrBlank()) { "A submission id is required" }
        authorize(token, params.agentId, session)
        require(confirm(token, RemotePolicyParams(params.agentId, request.ceiling, session)).enforced) { "Remote Policy ceiling is unconfirmed" }
        dispatch.send(params.copy(delivery = SendDelivery.QueueIfBusy, discovery = false))
    }

    context(_: Raise<ExecutionError>)
    suspend fun cancel(token: String, params: SessionParams) = execute {
        authorize(token, params.agentId, params.sessionId)
        dispatch.stop(params.sessionId)
    }

    context(_: Raise<ExecutionError>)
    suspend fun answer(token: String, params: RemoteAnswerParams): Boolean = execute {
        authorize(token, params.agentId, params.response.sessionId)
        dispatch.answer(params.response)
    }

    context(_: Raise<ExecutionError>)
    suspend fun receipt(token: String, params: RemoteReceiptParams): RemoteReceipt? = execute {
        authorize(token, params.agentId, params.sessionId)
        receipts.get(SendParams(params.agentId, params.sessionId, "", submissionId = params.submissionId))?.let {
            RemoteReceipt(it.runId, it.queued, it.consumption?.runId, it.consumption?.outcome?.name, it.consumption?.reason)
        }
    }

    context(_: Raise<ExecutionError>)
    suspend fun history(token: String, params: HistoryRangeParams): HistoryRangePage = execute {
        authorize(token, params.agentId, params.sessionId)
        throwing { log.historyRange(params) }
    }

    context(_: Raise<ExecutionError>)
    suspend fun open(token: String, params: SubscribeParams): Flow<ViewUpdate> {
        authorize(token, params.agentId, params.sessionId)
        if (params.limit !in 1..200 || (params.after?.let { it < 0 } == true)) raise(ExecutionError.Invalid("Invalid Session window"))
        return flow {
            val changes = Channel<SessionUpdate>(256)
            val subscriber = object : SessionLog.Subscriber {
                override val watching = false
                override fun offer(update: SessionUpdate): Boolean = changes.trySend(update).isSuccess.also {
                    if (!it) changes.close(IllegalStateException("The Session view fell behind"))
                }
            }
            var revision = 0L
            var position = 0
            try {
                throwing<ExecutionError, Unit> { authorize(token, params.agentId, params.sessionId) }
                log.subscribe(params.agentId, params.sessionId, params.after, params.limit, subscriber, params.rewrite)
                for (update in changes) {
                    throwing<ExecutionError, Unit> { authorize(token, params.agentId, params.sessionId) }
                    when (val change = update.forCaller(false).change) {
                        is SessionChange.Snapshot -> {
                            position = change.snapshot.seq
                            emit(ViewUpdate.Snapshot(revision++, ProtocolJson.encodeToJsonElement(SessionSnapshot.serializer(), change.snapshot)))
                        }
                        else -> {
                            if (change is SessionChange.Entry) position = change.seq + 1
                            emit(ViewUpdate.Delta(revision - 1, revision++, ProtocolJson.encodeToJsonElement(RemoteSessionDelta.serializer(), RemoteSessionDelta(position, change))))
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) { log.unsubscribeAll(subscriber) }
                changes.cancel()
            }
        }
    }
}

context(_: Raise<ExecutionError>)
private suspend inline fun <T> execute(block: () -> T): T = try { block() }
catch (e: CancellationException) { throw e }
catch (e: ServerException) {
    raise(when (e.error.code) {
        WireErrorCode.NotFound -> ExecutionError.NotFound(e.message.orEmpty())
        WireErrorCode.Forbidden -> ExecutionError.NotGranted
        WireErrorCode.Conflict -> ExecutionError.Conflict(e.message.orEmpty())
        WireErrorCode.InvalidParams -> ExecutionError.Invalid(e.message.orEmpty())
        else -> ExecutionError.Failed(e.message.orEmpty())
    })
}
catch (e: IllegalArgumentException) { raise(ExecutionError.Invalid(e.message ?: "Invalid Remote request")) }
catch (e: IllegalStateException) { raise(ExecutionError.Conflict(e.message ?: "The Session can't do that now")) }
