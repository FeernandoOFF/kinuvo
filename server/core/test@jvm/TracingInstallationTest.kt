package kinuvo.server

import kinuvo.sources.system

import kinuvo.sources.Sources

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.children
import kinuvo.server.plugin.deleteTree
import kinuvo.server.plugin.exists
import kinuvo.server.plugin.readText
import ai.koog.prompt.streaming.StreamFrame
import kinuvo.server.store.*
import kinuvo.testing.harness.scriptedModel
import kinuvo.protocol.session.AgentEvent
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.test.*
import kotlin.uuid.Uuid

private class TracingInstallationTestFixture {
    val files = AgentFiles(Path(SystemTemporaryDirectory, "tracing-installation-${Uuid.random()}"))

    fun cleanup() = deleteTree(files.home)
}

val TracingInstallationTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { TracingInstallationTestFixture() } closeWith { cleanup() } asContextForEach {
        test("installation traces chat and reflection by default") {
            with(it) {
                val runtime = testRuntime(ServerInstallation.assemble(files, sources = Sources.system(), database = inMemoryDatabase), modelFactory = {
                    scriptedModel { _, _ -> flowOf(StreamFrame.TextDelta("private-response-secret"), StreamFrame.End()) }
                })
                try {
                    val agent = runtime.store.agents().single()
                    val session = runtime.newSession(agent)
                    assertIs<AgentEvent.RunFinished>(runtime.composer.runner(agent, session.id).run(session.id, "private-input-secret").toList().last())
                    val history = runtime.store.entries(agent.id, session.id)
                    assertNull(runtime.reflect(agent, session.id, history).error)
                    val content = files.traces.children().filter { it.name.endsWith(".jsonl") }.joinToString("") { it.readText() }
                    assertTrue("invoke_agent ${agent.id}" in content)
                    assertTrue("chat scripted" in content)
                    assertTrue("Chat" in content)
                    assertTrue("Reflection" in content)
                    assertTrue(session.id.value in content)
                    assertFalse("private-" in content)
                } finally { runtime.close() }
            }
        }

        test("config can disable tracing without creating trace files") {
            with(it) {
                files.updateConfig { it.copy(tracing = false) }
                val dependencies = ServerInstallation.assemble(files, sources = Sources.system(), database = inMemoryDatabase)
                val runtime = testRuntime(dependencies, modelFactory = { scriptedModel { _, _ -> flowOf(StreamFrame.End()) } })
                try {
                    assertNull(dependencies.traces)
                    val agent = runtime.store.agents().single()
                    val session = runtime.newSession(agent)
                    assertIs<AgentEvent.RunFinished>(runtime.composer.runner(agent, session.id).run(session.id, "go").toList().last())
                    assertFalse(files.traces.exists())
                    assertFalse(files.config().tracing)
                } finally { runtime.close() }
            }
        }
    }
}
