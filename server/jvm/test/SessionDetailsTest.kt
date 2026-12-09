package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message

import ai.koog.prompt.streaming.StreamFrame
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class SessionDetailsTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val home = temporaryDirectories.create("harness-details").toFile()
}

val SessionDetailsTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { SessionDetailsTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("renames and favorites stay out of the models history") {
            with(it) {
                val seen = mutableListOf<List<Message>>()
                val harness = JvmAgentRuntime(Path(home.path), modelFactory = { scriptedModel { prompt, _ -> seen += prompt.messages; flowOf(StreamFrame.TextDelta("ok"), StreamFrame.End()) } }, plugins = emptyList())
                try {
                    val agent = harness.store.agents().single()
                    val session = harness.newSession(agent).id
                    harness.composer.runner(agent, session).run(session, "first message").toList()
                    val older = harness.newSession(agent).id
                    harness.composer.runner(agent, older).run(older, "other").toList()

                    assertEquals("Trip plans", harness.update(agent, session, "  Trip plans ", null).title)
                    assertTrue(harness.update(agent, session, null, true).let { it.favorite && it.title == "Trip plans" })
                    assertEquals(listOf(session), harness.log.page(agent.id, null, 1).favorites.map { it.id })
                    assertEquals(emptyList(), harness.log.page(agent.id, older.value, 1).favorites)

                    harness.composer.runner(agent, session).run(session, "again").toList()
                    assertEquals(listOf("first message", "again"), seen.last().filterIsInstance<Message.User>().map { it.textContent() })

                    val reset = harness.update(agent, session, " ", false)
                    assertEquals("first message", reset.title)
                    assertFalse(reset.favorite)
                } finally { harness.close() }
            }
        }
    }
}
