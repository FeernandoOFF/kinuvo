package kinuvo.server

import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionSession
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.ExecutionCapabilities

/** A factory for runner fixtures; each overrides [ExecutionFactory.open]. */
internal abstract class PortedFactory : ExecutionFactory

/** A session for runner fixtures that only scripts [submit]. */
internal abstract class PortedSession : ExecutionSession {
    override val capabilities: ExecutionCapabilities = ExecutionCapabilities()
    override suspend fun cancel() {}
    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
}
