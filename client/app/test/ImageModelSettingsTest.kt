package kinuvo.app

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.app.agent.chatModels
import kinuvo.app.navigation.Route
import kinuvo.app.navigation.SettingsSection
import kinuvo.app.settings.SettingsState
import kinuvo.protocol.model.*
import kinuvo.protocol.agent.AgentId
import kotlin.test.*

val ImageModelSettingsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    test("picker offers only image output models") {
        val state = SettingsState(Route.Settings(AgentId("agent"), SettingsSection.Providers), models = ModelsCatalog(listOf(
            ProviderModels("openai", "OpenAI", listOf(ModelInfo("vision", input = listOf("image")), ModelInfo("image", output = listOf("image")))),
            ProviderModels("custom/router", "Router", listOf(ModelInfo("multimodal", output = listOf("text", "image")))),
        )))
        assertEquals(listOf(ProviderModelRef("openai", "image"), ProviderModelRef("custom/router", "multimodal")), state.imageModels)
    }

    test("automatic shows ranked fallback") {
        val state = SettingsState(Route.Settings(AgentId("agent"), SettingsSection.Images), models = ModelsCatalog(listOf(
            ProviderModels("openai", "OpenAI", listOf("gpt-image-1", "gpt-image-1.5").map { ModelInfo(it, output = listOf("image")) }),
        )))
        assertNull(state.imageModel)
        assertEquals(ProviderModelRef("openai", "gpt-image-1.5"), state.automaticImageModel)
    }

    test("chat pickers skip image only models") {
        val group = ProviderModels("openai", "OpenAI", listOf(ModelInfo("gpt-image-1", output = listOf("image")), ModelInfo("gpt-5"), ModelInfo("multimodal", output = listOf("text", "image"))))
        assertEquals(listOf("gpt-5", "multimodal"), group.chatModels.map { it.id })
    }
}
