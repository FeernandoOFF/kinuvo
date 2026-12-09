package kinuvo.protocol.model

import de.infix.testBalloon.framework.core.testSuite
import kotlin.test.assertEquals

val ImageModelResolutionTest by testSuite {
    val chat = ProviderModelRef("custom/chat", "multimodal")
    val pinned = ProviderModelRef("openai", "gpt-image-1")
    val best = ProviderModelRef("openai", "gpt-image-1.5")
    val available = listOf(best, pinned, chat)
    data class Selection(val name: String, val chat: ProviderModelRef?, val pinned: ProviderModelRef?,
        val available: List<ProviderModelRef>, val expected: ProviderModelRef?)

    for (selection in listOf(
        Selection("prefers chat model", chat, pinned, available, chat),
        Selection("uses pinned fallback", null, pinned, available, pinned),
        Selection("automatic uses best available", null, null, available, best),
        Selection("skips unavailable choices", chat, pinned, listOf(best), best),
        Selection("empty catalog has no selection", chat, pinned, emptyList(), null),
    )) {
        test(selection.name) {
            assertEquals(selection.expected, resolveImageModel(selection.chat, selection.pinned, selection.available))
        }
    }

    test("ranks image families") {
        val catalog = ModelsCatalog(listOf(ProviderModels("openai", "OpenAI",
            listOf("dall-e-2", "gpt-image-1-mini", "gpt-image-1", "gpt-image-1.5", "dall-e-3")
                .map { ModelInfo(it, output = listOf("image")) })))
        assertEquals(listOf("gpt-image-1.5", "gpt-image-1", "gpt-image-1-mini", "dall-e-3", "dall-e-2"), catalog.imageModels().map { it.model })
    }
}
