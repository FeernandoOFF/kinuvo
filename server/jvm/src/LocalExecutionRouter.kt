package kinuvo.server.jvm

import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionSession
import kinuvo.harness.SessionBinding
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionConnection
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.SessionId

/** Sends each local connection type to its own adapter for gates, probe, discover and open alike, so a connection never advertises one adapter and launches another. */
internal class LocalExecutionRouter(private val acp: ExecutionFactory, private val claudeCode: ExecutionFactory, private val codex: ExecutionFactory) : ExecutionFactory {
    private fun adapter(config: HarnessConnection) = when (config.connection) {
        is ExecutionConnection.ClaudeCode -> claudeCode
        is ExecutionConnection.Codex -> codex
        else -> acp
    }

    override fun gates(config: HarnessConnection, mode: String?) = adapter(config).gates(config, mode)
    override suspend fun probe(config: HarnessConnection) = adapter(config).probe(config)
    override suspend fun discover(config: HarnessConnection, cwd: String) = adapter(config).discover(config, cwd)
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession = adapter(config).open(config, registration, binding)
    override suspend fun sessionDeleted(sessionId: SessionId) { listOf(acp, claudeCode, codex).forEach { it.sessionDeleted(sessionId) } }
    override fun locate(binary: String) = acp.locate(binary)
    override suspend fun install(argv: List<String>, timeoutMillis: Long) = acp.install(argv, timeoutMillis)
}
