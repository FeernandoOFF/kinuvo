package kinuvo.providers.codex

import kinuvo.sources.system
import kinuvo.sources.Sources
import kinuvo.testing.fixedSources

import kinuvo.testing.onlyIfEnv

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.testing.server.AgentRun
import kinuvo.testing.harness.*

import kinuvo.protocol.session.AgentEvent
import kinuvo.harness.builtin.AgentRun
import kinuvo.protocol.session.SessionEntry
import kinuvo.server.store.AgentFiles
import kotlinx.io.files.Path
import kinuvo.server.store.FileStore
import kinuvo.server.store.RoomSessions
import kinuvo.testing.server.inMemoryDatabase
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.assertTrue

private class CodexCompactionLiveTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val CodexCompactionLiveTest by testSuite(testConfig = TestConfig.testScope(false).onlyIfEnv("KINUVO_LIVE")) {
    testFixture { CodexCompactionLiveTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("compacts and keeps facts") {
            with(it) {

                val home = Path(temporaryDirectories.create("harness-test").toFile().path)
                val store = FileStore(AgentFiles(home), RoomSessions(inMemoryDatabase(home), fixedSources()))
                val base = store.agents().single()
                val agent = base.copy(config = base.config.copy(reasoning = "low", compactAtTokens = 500))
                val runner = AgentRun(agent, store, CodexProvider(CodexAuth(Sources.system())).model(agent.config), emptyList())
                val session = store.createSession(agent.id, "You are terse.")
                runBlocking {
                    runner.run(session.id, "My project codename is BLUEFIN. Just say ok.").toList()
                    store.append(agent.id, session.id, SessionEntry.AssistantMessage("The project is BLUEFIN. ".repeat(150)))
                    val events = runner.run(session.id, "What is my project codename? One word.").toList()
                    val answer = events.filterIsInstance<AgentEvent.TextMessageEnd>().joinToString { it.text }
                    assertTrue(events.any { it is AgentEvent.Compacted }, "expected compaction, got $events")
                    assertTrue("BLUEFIN" in answer.uppercase(), "got: $answer")
                    assertTrue(store.entries(agent.id, session.id).any { it is SessionEntry.Compaction })
                }
            }
        }
    }
}
