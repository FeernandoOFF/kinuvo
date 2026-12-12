package kinuvo.server.store

import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId

class CorruptSession(val sessionId: SessionId, val line: Int, val trailing: Boolean, cause: Throwable) :
    IllegalStateException("Corrupt Session '$sessionId' at line $line${if (trailing) " (trailing record; recovery required)" else ""}", cause)

internal fun validateOwnerId(agentId: AgentId) {
    require(SAFE_ID.matches(agentId.value)) { "Invalid Session owner ID" }
}

internal fun validateSessionId(sessionId: SessionId) {
    require(SAFE_ID.matches(sessionId.value)) { "Invalid Session ID" }
}

private val SAFE_ID = Regex("[A-Za-z0-9_-]{1,128}")
