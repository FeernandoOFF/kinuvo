package kinuvo.server.jvm

import kinuvo.harness.ExecutionFactory
import kinuvo.harness.HarnessGate
import kinuvo.harness.HarnessGates
import kinuvo.harness.HarnessToolCategory
import kinuvo.harness.SessionBinding
import kinuvo.protocol.execution.AgentRegistration
import kinuvo.protocol.execution.HarnessConnection

/** These transport fixtures run fixed scripts and text-only models with no executable tools. */
internal fun toolFreeHarness(delegate: ExecutionFactory): ExecutionFactory = object : ExecutionFactory by delegate {
    override fun gates(config: HarnessConnection, mode: String?) =
        HarnessGates(HarnessToolCategory.entries.associateWith { HarnessGate.Disabled })

    override suspend fun open(config: HarnessConnection, registration: AgentRegistration, binding: SessionBinding) =
        delegate.open(config, registration, binding)
}
