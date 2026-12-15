package kinuvo.harness

import arrow.core.raise.Raise
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.model.ProviderModelRef
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId

/** What a request without a Session is for; it selects the model. */
enum class ModelPurpose { Title, WorkflowStep, Reflection }

/**
 * One use of [Models]: usage is attributed to [agent], [sessionId] and [purpose]. [model] is an explicit provider and model
 * the caller carries, e.g. a Workflow step's override.
 */
data class ModelUse(val purpose: ModelPurpose, val agent: AgentId, val sessionId: SessionId? = null, val model: ProviderModelRef? = null)

/** The model a [ModelUse] runs on: [agent] is the Agent with that provider and model, as its requests are measured. */
class ModelChoice(val agent: Agent, val selection: ModelSelection, val client: ModelClient)

/** The kernel's model requests without a Session. */
interface Models {
    /**
     * The model [use] runs on: its explicit model, else the owner's utility model for the purpose, else the Agent's own. A
     * Hidden Session's content goes only to the model the Session pinned. Fails when the Agent may not use the provider.
     */
    suspend fun choose(use: ModelUse): ModelChoice

    /** The text of one request without tools on [choice], [use]'s model unless given; a failure is raised as its [ModelError]. */
    context(raise: Raise<ModelError>)
    suspend fun complete(use: ModelUse, instructions: String, history: List<SessionEntry>, choice: ModelChoice? = null): String
}
