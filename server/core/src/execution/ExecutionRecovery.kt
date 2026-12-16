package kinuvo.server.execution

import kinuvo.harness.RemoteCursor
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.execution.*
import kinuvo.protocol.session.*
import kinuvo.protocol.agent.AgentId
import kinuvo.server.storage.KinuvoDatabase
import kotlinx.serialization.Serializable

@Serializable
data class ExecutionRecovery(
    val agentId: AgentId,
    val sessionId: SessionId,
    val connection: HarnessConnection,
    val registration: AgentRegistration,
    val generation: String,
    val externalSessionId: String? = null,
    val support: ExecutionCapabilities = ExecutionCapabilities(),
    val failure: String? = null,
    val closed: Boolean = false,
    val lost: Boolean = false,
    val archived: Boolean = false,
    val submissions: Map<String, String?> = emptyMap(),
    val acceptedSubmissions: Set<String> = emptySet(),
    /** Written before older Servers logged a run's input; read so their records still recover it. */
    val inputCheckpoint: SessionEntry.UserMessage? = null,
    val draft: List<SessionEntry> = emptyList(),
    val checkpoint: List<SessionEntry> = emptyList(),
    val legacyOrder: Long? = null,
    val migrationId: String? = null,
    val reportCheckpoint: SessionEntry.ToolReport? = null,
    /** Why the native session was replaced, e.g. `mode_reset`: its next prompt carries a context handoff from the Session log. */
    val handoff: String? = null,
    /** A run's start and input while they are being logged, replayed after a crash; the log keeps each entry once. */
    val admission: List<SessionEntry> = emptyList(),
    val remoteCursor: RemoteCursor? = null,
)

internal val ExecutionRecovery.pendingRemoteRuns: Set<String>
    get() = remoteCursor?.submissions?.values.orEmpty().filterNot { it.terminal }.map { it.localRunId.value }.toSet()

/** Host-supplied atomic persistence; tests back it with an in-memory database. */
interface ExecutionRecoveryStore {
    suspend fun load(): List<ExecutionRecovery>
    suspend fun save(record: ExecutionRecovery)
    suspend fun commitRemote(record: ExecutionRecovery, write: suspend () -> Unit) {
        error("This host does not support atomic Remote checkpoints")
    }
    suspend fun delete(agentId: AgentId, sessionId: SessionId)
}

/** Execution bindings as rows in [database]'s execution binding table. */
class RoomExecutionRecoveryStore(private val database: KinuvoDatabase) : ExecutionRecoveryStore {
    private val json = ProtocolJson

    override suspend fun load(): List<ExecutionRecovery> = database.executionBindings.all().map { json.decodeFromString(ExecutionRecovery.serializer(), it.body) }

    override suspend fun save(record: ExecutionRecovery) = database.executionBindings.put(record.agentId, record.sessionId, json.encodeToString(ExecutionRecovery.serializer(), record))

    override suspend fun commitRemote(record: ExecutionRecovery, write: suspend () -> Unit) = database.transaction { write(); save(record) }

    override suspend fun delete(agentId: AgentId, sessionId: SessionId) { database.executionBindings.delete(sessionId) }
}
