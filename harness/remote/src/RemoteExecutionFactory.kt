package kinuvo.harness.remote

import kinuvo.server.plugin.Remote
import kinuvo.server.plugin.RemoteFailure
import kinuvo.harness.*
import kinuvo.protocol.execution.*
import kinuvo.protocol.WireErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope

/** Grant-scoped execution with confirmed Policy ceilings and durable view checkpoints. */
class RemoteExecutionFactory(
    private val remote: Remote,
    private val readiness: suspend (String, Boolean, String) -> Unit = { _, _, _ -> },
) : RemoteHarness {
    override fun gates(config: HarnessConnection, mode: String?) = HarnessGates.BuiltIn

    override val tunnelSupported get() = remote.tunnelSupported
    override suspend fun join(invite: String, device: String) = remote.join(invite, device)
    override suspend fun discover(linkId: String): RemoteExecutionResult {
        val client = remote.connect(linkId)
        try { return RemoteExecutionResult(agents = client.agents()) }
        finally { client.close() }
    }

    override suspend fun probe(config: HarnessConnection): ExecutionProbe {
        val remote = config.connection as? ExecutionConnection.Remote ?: return ExecutionProbe(ExecutionReadiness(true, false, "Not a remote connection", "unsupported"))
        return try { discover(remote.serverId); ExecutionProbe(ExecutionReadiness(true, true)) }
        catch (e: CancellationException) { throw e }
        catch (e: RemoteFailure) { ExecutionProbe(ExecutionReadiness(true, false, e.message, e.code)) }
        catch (_: Exception) { ExecutionProbe(ExecutionReadiness(true, false, "Remote Server unavailable", "host_offline")) }
    }

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession =
        open(config, registration, state, broker, scope, HarnessSink {}, state.store)

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession =
        open(config, registration, binding.state, binding.broker, binding.scope, binding.events, binding.store)

    private suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope, events: HarnessSink, store: RunStore?): ExecutionSession =
        openRemoteView(remote, readiness, config, registration, state, broker, scope, events, requireNotNull(store) { "A Remote view needs atomic checkpoints" })
}
