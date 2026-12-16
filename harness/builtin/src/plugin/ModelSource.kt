package kinuvo.harness.builtin.plugin

import kinuvo.harness.AgentConfig
import kinuvo.harness.ModelClient
import kinuvo.harness.ModelPolicy
import kinuvo.harness.builtin.AgentModel
import kinuvo.harness.builtin.KoogModelClient
import kinuvo.protocol.model.ModelInfo

/** Builds the [AgentModel] an Agent's config asks for; [id] is what `provider:` names in agent.yaml. A host registers it with the built-in harness. */
interface ModelSource : ModelPolicy {
    fun model(config: AgentConfig): AgentModel
    fun model(config: AgentConfig, info: ModelInfo?): AgentModel = model(config)

    /** The models this source runs, as its provider lists them. */
    suspend fun models(): List<ModelInfo>

    /** The same model as a [ModelClient], adapted through [KoogModelClient] by default. */
    fun client(config: AgentConfig, info: ModelInfo?): ModelClient = KoogModelClient(model(config, info), ::models)
}
