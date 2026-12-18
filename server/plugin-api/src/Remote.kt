package kinuvo.server.plugin

import kinuvo.harness.RemoteTunnel
import kinuvo.protocol.execution.*
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.*
import kotlinx.coroutines.flow.Flow

/** Host-owned transport. Credentials and SDK types never reach the adapter. */
interface Remote {
    val tunnelSupported: Boolean get() = false
    suspend fun join(invite: String, device: String): RemoteTunnel = error("Linking through Tailcat is unavailable")
    suspend fun connect(linkId: String): Connection

    interface Connection {
        val status: Status
        suspend fun poll(call: RemoteExecutionCall): RemoteExecutionResult
        suspend fun confirm(params: RemotePolicyParams): RemotePolicyConfirmation
        suspend fun create(params: RemoteCreateParams): SessionId
        suspend fun send(params: RemoteSendParams): SendResult
        suspend fun cancel(params: SessionParams)
        suspend fun answer(params: RemoteAnswerParams): Boolean
        fun view(params: SubscribeParams): Flow<Update>
        suspend fun history(params: HistoryRangeParams): HistoryRangePage
        suspend fun receipt(params: RemoteReceiptParams): RemoteReceipt?
        suspend fun close()
    }

    enum class Status { Online, Offline, Rejected }
    sealed interface Update {
        data class Snapshot(val sessionId: SessionId, val value: SessionSnapshot) : Update
        data class Delta(val sessionId: SessionId, val value: RemoteSessionDelta) : Update
    }
}

class RemoteFailure(val code: String, message: String) : IllegalStateException(message)
