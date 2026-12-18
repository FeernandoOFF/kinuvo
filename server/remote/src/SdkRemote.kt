package kinuvo.server.remote

import kinuvo.client.*
import kinuvo.harness.RemoteTunnel
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.WireErrorCode
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.agent.AgentRef
import kinuvo.protocol.device.Links
import kinuvo.protocol.device.TailcatPayload
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.server.plugin.Remote
import kinuvo.server.plugin.RemoteFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException

/** Shared host implementation; the harness receives only [Remote]. */
class SdkRemote(
    private val link: (String) -> SaveRemoteLink,
    private val serverId: String,
    tunnels: TailcatForwarder = UnsupportedTailcatForwarder,
    private val tunnel: (String) -> String? = { null },
) : Remote {
    private val forwards = SharedTailcatForwarder(tunnels)
    override val tunnelSupported get() = forwards.supported

    override suspend fun join(invite: String, device: String): RemoteTunnel {
        val text = requireNotNull(Links.parseTailcatLink(invite)) { "That is not a Server link invite" }
        check(forwards.supported) { "Linking through Tailcat is not supported on this platform yet" }
        val paired = forwards.pair(text, device)
        val payload = try { ProtocolJson.decodeFromString(TailcatPayload.serializer(), paired.payload) }
        catch (_: SerializationException) { throw IllegalArgumentException("That invite is not from Share Agents on another Server") }
        return RemoteTunnel(paired.link, requireNotNull(payload.link) { "That invite pairs a Device. Use Share Agents on the other Server" })
    }

    override suspend fun connect(linkId: String): Remote.Connection = translated {
        val saved = link(linkId)
        val secret = if (saved.url.startsWith("tailcat:")) requireNotNull(tunnel(linkId)) { "Tailcat link missing; link the Server again" } else null
        val client = KinuvoClient(saved.url, "Kinuvo Server link", token = saved.token, allowCleartext = true,
            transport = secret?.let { tailcatHttpTransport(it, forwards, saved.token) })
        try {
            val result = withTimeout(15_000) { client.connect() }
            require(result.capabilities.serverId != serverId) { "A Server cannot link to itself" }
            require(!result.management) { "Use an execution exposure token, not a management credential" }
            Connection(client)
        } catch (e: Throwable) { client.close(); throw e }
    }

    private class Connection(private val client: KinuvoClient) : Remote.Connection {
        override val status get() = when (val state = client.state.value) {
            is ConnectionState.Connected -> Remote.Status.Online
            is ConnectionState.Disconnected -> if (state.rejected) Remote.Status.Rejected else Remote.Status.Offline
            else -> Remote.Status.Offline
        }
        override suspend fun poll(call: RemoteExecutionCall) = translated { client.call(ExecutionOperations.CallRemote, call) }
        override suspend fun confirm(params: RemotePolicyParams) = translated { client.call(ExecutionOperations.RemotePolicy, params) }
        override suspend fun create(params: RemoteCreateParams) = translated { client.call(ExecutionOperations.RemoteCreate, params).id }
        override suspend fun send(params: RemoteSendParams) = translated { client.call(ExecutionOperations.RemoteSend, params) }
        override suspend fun cancel(params: SessionParams) = translated { client.call(ExecutionOperations.RemoteCancel, params) }
        override suspend fun answer(params: RemoteAnswerParams) = translated { client.call(ExecutionOperations.RemoteAnswer, params) }
        override suspend fun history(params: HistoryRangeParams) = translated { client.call(ExecutionOperations.RemoteHistory, params) }
        override suspend fun receipt(params: RemoteReceiptParams) = translated { client.call(ExecutionOperations.RemoteReceipt, params) }

        override fun view(params: SubscribeParams): Flow<Remote.Update> = flow {
            coroutineScope {
                val updates = Channel<Remote.Update>(256)
                val watched = client.observe(ExecutionOperations.RemoteSession, params, { snapshot, _ -> snapshot }) { change ->
                    val update = when (change) {
                        is ViewChange.Snapshot -> Remote.Update.Snapshot(params.sessionId, change.value)
                        is ViewChange.Delta -> Remote.Update.Delta(params.sessionId, change.value)
                    }
                    if (!updates.trySend(update).isSuccess) updates.close(RemoteFailure(WireErrorCode.Unavailable, "The Remote view fell behind"))
                }
                val failed = launch { watched.error.collect { error -> if (error != null) updates.close(RemoteFailure(error.code, error.message)) } }
                val rejected = launch { client.state.collect { state -> if (state is ConnectionState.Disconnected && state.rejected) updates.close(RemoteFailure(WireErrorCode.Unauthenticated, "Remote access revoked")) } }
                try { for (update in updates) emit(update) }
                finally { failed.cancelAndJoin(); rejected.cancelAndJoin(); watched.close(); updates.cancel() }
            }
        }
        override suspend fun close() { client.close() }
    }
}

private suspend inline fun <T> translated(block: () -> T): T = try { block() }
catch (e: CancellationException) { throw e }
catch (e: AuthException) { throw RemoteFailure(WireErrorCode.Unauthenticated, "Remote access revoked") }
catch (e: ProtocolMismatchException) { throw RemoteFailure(WireErrorCode.ProtocolMismatch, e.message.orEmpty()) }
catch (e: DisconnectedException) { throw RemoteFailure(WireErrorCode.Unavailable, "Remote Server unavailable") }
catch (e: KinuvoException) { throw RemoteFailure(e.code, e.message.orEmpty()) }
