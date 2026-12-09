package kinuvo.server.jvm

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import kinuvo.testing.onlyIfEnv
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.providers.codex.*

import kinuvo.protocol.session.AgentEvent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class CodexExecLiveTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val CodexExecLiveTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { CodexExecLiveTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("writes and runs in host workspace", testConfig = TestConfig.onlyIfEnv("KINUVO_LIVE")) {
            with(it) {
                val home = temporaryDirectories.create("harness-live-exec").toFile()
                val ws = temporaryDirectories.create("harness-ws").toFile().canonicalFile
                val harness = JvmAgentRuntime(Path(home.path))
                val agent = harness.store.agents().single().let {
                    it.copy(config = it.config.copy(reasoning = "low", exec = "host", workspace = listOf(ws.path), approvals = "full"))
                }
                val session = harness.newSession(agent)
                val events = runBlocking {
                    harness.composer.runner(agent).run(session.id, "Create hello.txt containing exactly 'hi from harness', then run `wc -c hello.txt` and tell me the byte count.").toList()
                }
                val tools = events.filterIsInstance<AgentEvent.ToolCallStart>().map { it.toolCallName }
                assertEquals("hi from harness", File(ws, "hello.txt").readText().trim())
                assertTrue("shell" in tools, "tools: $tools")
                assertTrue(events.filterIsInstance<AgentEvent.TextMessageEnd>().any { "15" in it.text || "16" in it.text }, "$events")
            }
        }
    }
}
