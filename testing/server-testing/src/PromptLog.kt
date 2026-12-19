package kinuvo.testing.server

import kinuvo.harness.ExecutionBroker
import kinuvo.harness.NativeHarness
import kinuvo.harness.ExecutionAcceptance
import kinuvo.harness.ExecutionInput
import kinuvo.harness.ExecutionSession
import kinuvo.harness.ExecutionState
import kinuvo.harness.ReflectionTurn
import kinuvo.harness.SessionBinding
import kinuvo.harness.SteeringSource
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.HarnessConnection
import kinuvo.protocol.session.SessionId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Every prompt the built-in harness was given, oldest first. */
class PromptLog {
    private val seen = MutableStateFlow(emptyList<ExecutionInput>())

    private val reflected = MutableStateFlow(emptyList<SessionId>())

    val inputs: List<ExecutionInput> get() = seen.value

    /** The Sessions whose Reflection the harness ran, oldest first. */
    val reflections: List<SessionId> get() = reflected.value

    internal fun add(input: ExecutionInput) = seen.update { it + input }

    internal fun reflected(session: SessionId) = reflected.update { it + session }
}

internal fun NativeHarness.recording(log: PromptLog): NativeHarness {
    val factory = this
    return object : NativeHarness by factory {
        override suspend fun reflect(agentId: AgentId, sessionId: SessionId, turn: ReflectionTurn) { log.reflected(sessionId); factory.reflect(agentId, sessionId, turn) }
        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, state: ExecutionState, broker: ExecutionBroker, scope: CoroutineScope): ExecutionSession {
            val session = factory.open(config, registration, state, broker, scope)
            return object : ExecutionSession by session {
                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { log.add(input); return session.prompt(input) }
                override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance { log.add(input); return session.submit(input, steering) }
            }
        }
        override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding): ExecutionSession {
            val session = factory.open(config, registration, binding)
            return object : ExecutionSession by session {
                override suspend fun prompt(input: ExecutionInput): ExecutionAcceptance { log.add(input); return session.prompt(input) }
                override suspend fun submit(input: ExecutionInput, steering: SteeringSource): ExecutionAcceptance { log.add(input); return session.submit(input, steering) }
            }
        }
    }
}
