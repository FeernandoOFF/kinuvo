package kinuvo.server.jvm

import kinuvo.sources.Sources
import kinuvo.sources.system
import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.testing.harness.TemporaryDirectories
import kinuvo.server.reflection.*
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.providers.codex.CodexAuth
import kinuvo.server.plugin.PrivateFile
import kinuvo.providers.codex.CodexProvider
import kinuvo.protocol.knowledge.*
import kinuvo.protocol.reflection.*
import kinuvo.protocol.session.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kinuvo.server.SessionLog
import kinuvo.server.providers.ModelProviders

private val systemSources = Sources.system()

private class ReflectionActivityTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()
}

val ReflectionActivityTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ReflectionActivityTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("publishes live activity and persists completed empty and failed passes") {
            with(it) {
                val home = temporaryDirectories.create("reflection-activity").toFile()
                var outcome = "saved"
                lateinit var harness: JvmAgentRuntime
                var sessionId = SessionId("")
                val model = scriptedModel { prompt, tools ->
                    val instructions = prompt.messages.filterIsInstance<Message.System>().firstOrNull()?.textContent().orEmpty()
                    val history = prompt.messages
                     flow {
                    val agent = harness.store.agents().single()
                    val caught = mutableListOf<SessionUpdate>()
                    val subscriber = SessionLog.Subscriber { caught += it; true }
                    harness.log.subscribe(agent.id, sessionId, null, 100, subscriber)
                    assertNotNull(caught.map { it.change }.filterIsInstance<SessionChange.Snapshot>().single().snapshot.state.reflectionId)
                    assertEquals(SessionStatus.Idle, harness.log.status(sessionId))
                    harness.log.unsubscribeAll(subscriber)
                    val knowledgeStage = tools.singleOrNull()?.name == "knowledge"
                    val memoryStage = tools.singleOrNull()?.name == "memory"
                    if (knowledgeStage) assertTrue("People go in person notes" in history.first { it is Message.User && it.textContent().startsWith("Background Reflection instructions:") }.textContent())
                    emitAll(when {
                        outcome == "failed" -> error("Provider unavailable")
                        outcome == "empty" || history.toolResults.isNotEmpty() -> flowOf(StreamFrame.TextDelta("Finished."), StreamFrame.End())
                        knowledgeStage -> flowOf(
                            StreamFrame.ToolCallComplete("c1", "knowledge", """{"action":"create","type":"person","title":"Ana","reason":"Family","evidence":"user-1: sister Ana"}"""),
                            StreamFrame.End(),
                        )
                        memoryStage -> flowOf(
                            StreamFrame.ToolCallComplete("c2", "memory", """{"action":"add","target":"memory","content":"Use examples"}"""),
                            StreamFrame.ToolCallComplete("c3", "memory", """{"action":"add","target":"user","content":"Lives in Dublin"}"""),
                            StreamFrame.End(),
                        )
                        else -> flowOf(StreamFrame.End())
                    })
                } }
                harness = JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { model }, plugins = emptyList(), sources = systemSources)
                harness.saveKnowledge(KnowledgeSettings(conventions = mapOf("markdown" to "People go in person notes")))
                val agent = harness.store.agents().single()
                sessionId = harness.newSession(agent).id
                val reflector = Reflector(harness, CoroutineScope(Dispatchers.Default), busy = { false })
                val updates = mutableListOf<SessionUpdate>()
                val subscriber = SessionLog.Subscriber { updates += it; true }
                harness.log.subscribe(agent.id, sessionId, null, 100, subscriber)
                harness.store.append(agent.id, sessionId, SessionEntry.UserMessage("My sister Ana lives in Dublin. Examples help."))
                harness.store.append(agent.id, sessionId, SessionEntry.AssistantMessage("Noted"))
                assertEquals(2, reflector.reflect(agent, sessionId))
                assertEquals(0, reflector.reflect(agent, sessionId))
                val saved = harness.store.entries(agent.id, sessionId).filterIsInstance<SessionEntry.Reflection>().single()
                assertEquals(ReflectionResult(memory = 1, userNotes = 1, proposals = saved.result.proposals, measurements = saved.result.measurements,
                    memoryChanges = listOf(ReflectionMemoryChange("memory", "", "- Use examples\n"), ReflectionMemoryChange("user", "", "- Lives in Dublin\n"))), saved.result)
                val proposal = saved.result.proposals.single()
                assertEquals(null, harness.knowledge.find("Ana"))
                val review = ReflectionReview(harness)
                review.respond(agent, sessionId, proposal.id, true)
                review.respond(agent, sessionId, proposal.id, true)
                assertEquals("Ana", harness.knowledge.find("Ana")?.title)
                assertEquals(1, harness.knowledge.changes().size)
                assertEquals(1, harness.store.entries(agent.id, sessionId).filterIsInstance<SessionEntry.ReflectionReview>().size)
                assertTrue(updates.any { (it.change as? SessionChange.Item)?.event == AgentEvent.ReflectionStarted(saved.id) })
                assertTrue(updates.any { (it.change as? SessionChange.Entry)?.entry == saved })
                assertEquals(saved, harness.store.entries(agent.id, sessionId).filterIsInstance<SessionEntry.Reflection>().single())

                outcome = "empty"
                harness.store.append(agent.id, sessionId, SessionEntry.UserMessage("Thanks"))
                harness.store.append(agent.id, sessionId, SessionEntry.AssistantMessage("Noted"))
                assertEquals(0, reflector.reflect(agent, sessionId))
                outcome = "failed"
                harness.store.append(agent.id, sessionId, SessionEntry.UserMessage("Something else"))
                harness.store.append(agent.id, sessionId, SessionEntry.AssistantMessage("Noted"))
                assertEquals(0, reflector.reflect(agent, sessionId))
                val results = harness.store.entries(agent.id, sessionId).filterIsInstance<SessionEntry.Reflection>()
                assertEquals(3, results.size)
                assertEquals(ReflectionResult(), results[1].result.copy(measurements = emptyList()))
                assertEquals(List(3) { "Provider unavailable" }, results[2].result.error?.lines())
                val caught = mutableListOf<SessionUpdate>()
                harness.log.subscribe(agent.id, sessionId, null, 100, SessionLog.Subscriber { caught += it; true })
                assertEquals(null, caught.map { it.change }.filterIsInstance<SessionChange.Snapshot>().single().snapshot.state.reflectionId)
                assertEquals(SessionStatus.Idle, harness.log.status(sessionId))
            }
        }
    }
}
