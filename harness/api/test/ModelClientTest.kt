package kinuvo.harness

import arrow.core.Either
import arrow.core.raise.either
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.model.ModelInfo
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertEquals

private class FakeModelClient(private vararg val events: ModelEvent) : ModelClient {
    override suspend fun models() = listOf(ModelInfo("fake"))
    override fun stream(request: ModelRequest): Flow<ModelEvent> = flowOf(*events)
}

private val request = ModelRequest("fake", "Be brief.", listOf(SessionEntry.UserMessage("hi")))

val ModelClientTest by testSuite(testConfig = TestConfig.testScope(true)) {
    test("complete collects text, reasoning, tool calls and usage, passing each event on") {
        val seen = mutableListOf<ModelEvent>()
        val events = arrayOf(
            ModelEvent.ReasoningDelta("think"), ModelEvent.Reasoning("thought", "r1", "secret"),
            ModelEvent.TextDelta("Hel"), ModelEvent.TextDelta("lo"),
            ModelEvent.ToolCall("c1", "echo", """{"value":"hi"}"""),
            ModelEvent.Finished(FinishReason.ToolCalls, ModelUsage(3, 2, 5)),
        )
        val result = either { FakeModelClient(*events).complete(request) { seen += it } }
        assertEquals(Either.Right(ModelResponse("Hello", listOf(ModelEvent.Reasoning("thought", "r1", "secret")),
            listOf(ModelEvent.ToolCall("c1", "echo", """{"value":"hi"}""")), FinishReason.ToolCalls, ModelUsage(3, 2, 5))), result)
        assertEquals(events.toList(), seen)
    }

    test("a failed stream raises its error") {
        val result = either { FakeModelClient(ModelEvent.TextDelta("par"), ModelEvent.Failed(ModelError.Quota("insufficient_quota"))).complete(request) }
        assertEquals(Either.Left(ModelError.Quota("insufficient_quota")), result)
        assertEquals(false, ModelError.Quota("q").retryable)
        assertEquals(true, ModelError.Unavailable("u").retryable)
    }

    test("a stream without a finish raises Incomplete") {
        val result = either { FakeModelClient(ModelEvent.TextDelta("par")).complete(request) }
        assertEquals(true, (result as Either.Left).value is ModelError.Incomplete)
    }
}
