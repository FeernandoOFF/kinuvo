package kinuvo.harness.builtin

import ai.koog.agents.core.agent.GraphAIAgent
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.RunId
import kotlinx.io.files.Path

interface AgentTracing : AutoCloseable {
    /** Traces a Koog graph run: Routines and Reflection. */
    fun install(context: GraphAIAgent.FeatureContext, agentId: AgentId, sessionId: SessionId, runId: RunId, kind: RequestKind)

    /** Spans for one run of the built-in loop; the caller closes it when the run ends. */
    fun run(agentId: AgentId, sessionId: SessionId, runId: RunId, kind: RequestKind): RunTrace = RunTrace.None
}

expect fun localTracing(traces: Path): AgentTracing
