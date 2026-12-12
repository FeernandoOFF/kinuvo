package kinuvo.server.embedded

import kinuvo.harness.builtin.plugin.ModelSource
import kinuvo.protocol.model.ModelInfo
import kinuvo.server.providers.ModelProvider

/** A model provider whose source and admin halves are one object, as hosts register them. */
internal interface TestModelProvider : ModelProvider, ModelSource {
    override suspend fun models(): List<ModelInfo> = emptyList()
}
