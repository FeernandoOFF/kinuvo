package kinuvo.server

import kinuvo.harness.ExecutionBroker
import kinuvo.harness.ExecutionFactory
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionAcceptance
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionState
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.ExecutionCapabilities
import kinuvo.protocol.execution.HarnessConnection
import kotlinx.coroutines.CoroutineScope

/** A factory for runner fixtures that only opens ported sessions, i.e. [ExecutionFactory.open] with a binding. */
internal abstract class PortedFactory : ExecutionFactory {
    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession = error("Legacy open")
}

/** A session for runner fixtures that only scripts [submit]; a legacy [prompt] fails. */
internal abstract class PortedSession : ExecutionSession {
    override val capabilities: ExecutionCapabilities = ExecutionCapabilities()
    override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance = error("Legacy prompt")
    override suspend fun cancel() {}
    override suspend fun answer(requestId: InteractionId, answer: InteractionAnswer) {}
}
