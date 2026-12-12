package kinuvo.providers.codex

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.testing.onlyIfEnv

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.*
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.AgentConfig
import kinuvo.protocol.session.SessionEntry
import kotlinx.coroutines.runBlocking
import kotlin.test.assertTrue

val CodexReasoningLiveTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_LIVE")) {
    test("replays reasoning across turns") {

        val model = openAIModel(AgentConfig(reasoning = "medium"), codexLLMClient(CodexAuth(Sources.system())))
        val history = mutableListOf<SessionEntry>(SessionEntry.UserMessage("How many primes are between 100 and 150? Answer with the number only."))
        runBlocking {
            val text = StringBuilder()
            model.request("Think carefully.", history, emptyList()).collect {
                if (it is StreamFrame.ReasoningComplete) history += SessionEntry.Reasoning(it.summary.orEmpty().joinToString(), it.id, it.encrypted)
                if (it is StreamFrame.TextDelta) text.append(it.text)
            }
            history += SessionEntry.AssistantMessage(text.toString())
            history += SessionEntry.UserMessage("Now list them.")
            val second = StringBuilder()
            model.request("Think carefully.", history, emptyList()).collect { if (it is StreamFrame.TextDelta) second.append(it.text) }
            assertTrue(history.any { it is SessionEntry.Reasoning && it.encrypted != null }, "no encrypted reasoning captured")
            assertTrue("149" in second, "got: $second")
        }
    }
}
