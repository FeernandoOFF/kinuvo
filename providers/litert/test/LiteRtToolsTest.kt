package kinuvo.providers.litert

import kinuvo.sources.system
import kinuvo.sources.Sources
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.protocol.model.ModelTier
import kinuvo.harness.AgentConfig
import kotlin.test.*
import kinuvo.harness.ModelProfile

private class LiteRtToolsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    fun provider() = LiteRtProvider(temporaryDirectories.create("kinuvo-litert").toFile(), Sources.system().dispatchers.io)
}

val LiteRtToolsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { LiteRtToolsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("declares tiers and does not send the session instructions", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val provider = provider()
                    assertEquals(mapOf("qwen3-0.6b" to ModelTier.Micro, "gemma-4-e2b" to ModelTier.Small, "gemma-4-e4b" to ModelTier.Small), localModels.associate { it.id to it.tier })
                    localModels.forEach { assertFalse(provider.model(AgentConfig(provider = "local", model = it.id)).instructionsInPrompt) }
                }
            }
        }

        test("caps tools per model") {
            with(it) {
                val provider = provider()
                fun cap(id: String, tier: ModelTier) = provider.profile(id, ModelProfile.of(tier)).tools.cap
                assertEquals(5, cap("qwen3-0.6b", ModelTier.Micro))
                assertEquals(8, cap("gemma-4-e2b", ModelTier.Small))
                assertEquals(10, cap("gemma-4-e4b", ModelTier.Small))
                assertEquals(ModelProfile.of(ModelTier.Mid).tools.cap, cap("gemma-4-e4b", ModelTier.Mid))
            }
        }
    }
}
