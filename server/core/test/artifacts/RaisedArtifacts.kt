package kinuvo.server.artifacts

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.artifact.ArtifactError
import kinuvo.protocol.session.SessionId
import kinuvo.server.throwing

/** [Artifacts] for tests that want a declared failure thrown. */
class RaisedArtifacts(private val artifacts: Artifacts) {
    suspend fun get(id: String) = throwing<ArtifactError, _> { artifacts.get(id) }
    suspend fun files(id: String) = throwing<ArtifactError, _> { artifacts.files(id) }
    suspend fun readFile(id: String, path: String, offset: Long = 0, length: Int = kinuvo.protocol.artifact.ArtifactBundle.CHUNK_BYTES) = throwing<ArtifactError, _> { artifacts.readFile(id, path, offset, length) }
    suspend fun fileBytes(id: String, path: String) = throwing<ArtifactError, _> { artifacts.fileBytes(id, path) }
    suspend fun replace(id: String, content: String) = throwing<ArtifactError, _> { artifacts.replace(id, content) }
    suspend fun delete(id: String) = throwing<ArtifactError, _> { artifacts.delete(id) }
    suspend fun writeFiles(id: String, agentId: AgentId, sessionId: SessionId?, files: Map<String, ByteArray>) = throwing<ArtifactError, _> { artifacts.writeFiles(id, agentId, sessionId, files) }
    suspend fun deleteFile(id: String, agentId: AgentId, sessionId: SessionId?, path: String) = throwing<ArtifactError, _> { artifacts.deleteFile(id, agentId, sessionId, path) }
    suspend fun update(id: String, agentId: AgentId, sessionId: SessionId?, title: String? = null, transform: (String) -> String) = throwing<ArtifactError, _> { artifacts.update(id, agentId, sessionId, title, transform) }
}

val Artifacts.raised get() = RaisedArtifacts(this)
