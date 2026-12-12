package kinuvo.server.knowledge

import kinuvo.testing.testClock

import kinuvo.testing.testToday

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.reflect
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.harness.AgentDoc
import kinuvo.server.TestHome
import kinuvo.server.store.FileKnowledgeChangeLog
import kinuvo.server.store.MarkdownKnowledgeSource
import kinuvo.protocol.tool.ToolNames
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.reflection.ReflectionResult
import kinuvo.protocol.reflection.ReflectionMemoryChange
import kinuvo.protocol.agent.ConfigScope
import kinuvo.protocol.plugin.PluginInstanceId
import kinuvo.protocol.plugin.ToolIdentity
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kotlinx.coroutines.flow.flow
import ai.koog.prompt.message.ResponseMetaInfo
import kinuvo.harness.builtin.TokenUsageCapture
import kotlinx.coroutines.currentCoroutineContext
import kinuvo.server.skills.load
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class ReflectionTestFixture {
    val home = TestHome()
    val knowledge = Knowledge({ MarkdownKnowledgeSource(Path(home.files.home, "vault")) }, FileKnowledgeChangeLog(home.files.knowledgeChanges), clock = testClock)
    val reflection = Reflection(knowledge, home.docs) { testToday() }
}

val ReflectionTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ReflectionTestFixture() } asContextForEach {
        test("stage prompts give user facts and world facts their own homes") {
            with(it) {
                val memory = ReflectionStage.Memory.instructions
                assertTrue("User Notes (target=user): facts about the user themself: where they live, their relationships, preferences, communication and work style." in memory)
                assertTrue("correct stale facts such as an outdated location" in memory)
                assertTrue("Knowledge holds records about the user's world: other people's details, projects, places, organizations, events; Skills hold procedures." in memory)
                val knowledge = ReflectionStage.Knowledge.instructions
                assertTrue("The user's own facts and preferences belong in User Notes; procedures belong in Skills." in knowledge)
                assertTrue("create one only for a subject the user will come back to" in knowledge)
            }
        }

        test("later stages see earlier edits and proposal actions and titles", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    home.docs.write(home.agent.id, AgentDoc.UserNotes, "- Lives in Cork\n- Likes tea\n")
                    knowledge.create("project", "Harbour", body = "A project")
                    val seen = mutableListOf<ReflectionStage>()
                    val model = scriptedModel { prompt, tools ->
                        if (prompt.messages.toolResults.isNotEmpty()) return@scriptedModel flowOf(StreamFrame.End())
                        val stage = ReflectionStage.entries.first { it.instructions in prompt.messages.first().textContent() }
                        seen += stage
                        val review = prompt.messages.first().textContent()
                        if (stage == ReflectionStage.Memory) {
                            assertFalse("Saved earlier in this Reflection:" in review)
                            flowOf(
                                StreamFrame.ToolCallComplete("memory", tools.single().name,
                                    """{"target":"memory","operations":[{"action":"add","content":"Clear the cache after changing the SDK"}]}"""),
                                StreamFrame.ToolCallComplete("user", tools.single().name,
                                    """{"target":"user","operations":[{"action":"replace","old_text":"Lives in Cork","content":"Lives in Dublin"},{"action":"add","content":"Prefers concise answers with one example"},{"action":"add","content":"Ana is the user's sister"}]}"""),
                                StreamFrame.End(),
                            )
                        } else {
                            val saved = review.substringAfter("Saved earlier in this Reflection:").substringBefore("Review these source entries:")
                            assertTrue("- Memory added: Clear the cache after changing the SDK" in saved)
                            assertTrue("- User Notes removed: Lives in Cork" in saved)
                            assertTrue("- User Notes added: Lives in Dublin" in saved)
                            assertTrue("- User Notes added: Prefers concise answers with one example" in saved)
                            assertTrue("- User Notes added: Ana is the user's sister" in saved)
                            assertFalse("Likes tea" in saved)
                            assertTrue("Keep one home per fact: extend earlier work with distinct details, and skip what it already covers." in saved)
                            if (stage == ReflectionStage.Knowledge) {
                                assertFalse("Knowledge proposal:" in saved)
                                flowOf(
                                    StreamFrame.ToolCallComplete("project", tools.single().name,
                                        """{"action":"update","ref":"Harbour","append":"Ana leads the project","reason":"Project owner","evidence":"user-0"}"""),
                                    StreamFrame.ToolCallComplete("person", tools.single().name,
                                        """{"action":"create","type":"person","title":"Ana","append":"Leads Harbour","reason":"Project lead","evidence":"user-0"}"""),
                                    StreamFrame.End(),
                                )
                            } else {
                                assertTrue("- Knowledge proposal: update Harbour" in saved)
                                assertTrue("- Knowledge proposal: create Ana" in saved)
                                assertTrue("Proposals still await the user's Approval." in saved)
                                flowOf(StreamFrame.End())
                            }
                        }
                    }
                    val result = Reflection(knowledge, home.docs, home.skills) { testToday() }.reflect(home.agent, model, SessionId("s1"), listOf(
                        SessionEntry.UserMessage("I moved to Dublin. I prefer concise answers with one example. Ana is my sister and leads Harbour. Clearing the cache fixed the SDK change."),
                    ))
                    assertEquals(null, result.error)
                    assertEquals(ReflectionStage.entries.toList(), seen)
                    assertEquals(2, result.memoryChanges.size)
                    assertEquals(2, result.proposals.size)
                }
            }
        }

        test("exhausted stage does not spend the next stages budget", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var memoryRequests = 0
                    val later = mutableListOf<String>()
                    val model = scriptedModel { _, tools ->
                        val memory = tools.singleOrNull()?.name == "memory"
                        if (memory) {
                            memoryRequests++
                            flowOf(StreamFrame.ToolCallComplete("m-$memoryRequests", tools.single().name,
                                """{"target":"memory","operations":[{"action":"add","content":"Fact $memoryRequests"}]}"""), StreamFrame.End())
                        } else {
                            later += tools.first().name
                            flowOf(StreamFrame.End())
                        }
                    }
                    val result = Reflection(knowledge, home.docs, home.skills) { testToday() }.reflect(home.agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Review")))
                    assertTrue("Memory stopped at the iteration limit" in result.error.orEmpty())
                    assertTrue(memoryRequests > 10)
                    assertEquals(2, later.size)
                    assertTrue(result.proposals.isEmpty())
                }
            }
        }

        test("repeated failures use canonical arguments and stop the stage", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var requests = 0
                    val agent = home.agent.copy(config = home.agent.config.copy(tools = listOf(ToolNames.MEMORY)))
                    val model = scriptedModel { prompt, tools ->
                        val results = prompt.messages.toolResults
                        if (requests > 1) assertTrue("This exact call already failed" in results.last().output)
                        val args = if (requests++ % 2 == 0) """{"action":"remove","target":"memory","old_text":"missing"}"""
                            else """{"old_text":"missing","target":"memory","action":"remove"}"""
                        flowOf(StreamFrame.ToolCallComplete("call-$requests", tools.single().name, args), StreamFrame.End())
                    }
                    val result = reflection.reflect(agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Review this")))
                    assertEquals(3, requests)
                    assertTrue("kept repeating a tool call that failed" in result.error.orEmpty())
                    assertEquals(2, result.error.orEmpty().lines().count { "This exact call already failed" in it })
                }
            }
        }

        test("streamed reasoning and generated call ids survive the tool loop", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var requests = 0
                    val agent = home.agent.copy(config = home.agent.config.copy(tools = listOf(ToolNames.MEMORY)))
                    val model = scriptedModel { prompt, tools ->
                        if (requests++ == 0) flowOf(
                            StreamFrame.ReasoningComplete("reason", emptyList(), listOf("remember"), encrypted = "encrypted"),
                            StreamFrame.ToolCallComplete(null, tools.single().name, """{"action":"add","target":"memory","content":"Use examples"}"""),
                            StreamFrame.End(),
                        ) else {
                            val parts = prompt.messages.flatMap { it.parts }
                            assertEquals("encrypted", parts.filterIsInstance<ai.koog.prompt.message.MessagePart.Reasoning>().single().encrypted)
                            val call = parts.filterIsInstance<ai.koog.prompt.message.MessagePart.Tool.Call>().single()
                            assertTrue(!call.id.isNullOrBlank())
                            assertEquals(call.id, prompt.messages.toolResults.single().id)
                            flowOf(StreamFrame.End())
                        }
                    }
                    val result = reflection.reflect(agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Examples help")))
                    assertEquals(null, result.error)
                    assertEquals(1, result.memory)
                    assertEquals(2, result.measurements.size)
                }
            }
        }

        test("blocked tools are not offered to reflection", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val memory = "memory"
                    val model = scriptedModel { _, tools ->
                        assertFalse(tools.any { it.name == memory })
                        flowOf(StreamFrame.TextDelta("Nothing to save."), StreamFrame.End())
                    }
                    Reflection(knowledge, home.docs, denied = { kinuvo.protocol.approval.DenyRules(tools = listOf("memory")) }) { testToday() }
                        .reflect(home.agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Remember I like tea.")))
                    assertEquals("", home.docs.read(home.agent.id, AgentDoc.Memory))
                }
            }
        }

        test("curates persistent memory and user notes alongside knowledge", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    home.docs.write(home.agent.id, AgentDoc.Memory, "- Keep replies concise\n")
                    home.docs.write(home.agent.id, AgentDoc.UserNotes, "- Lives in Cork\n- Likes tea\n")
                    val model = scriptedModel { prompt, tools ->
                        val history = prompt.messages
                        val instructions = history.first { it is Message.User && it.textContent().startsWith("Background Reflection instructions:") }.textContent()
                        val personal = tools.single().name == "memory"
                        if (personal) {
                            assertTrue("Keep replies concise" in instructions)
                            assertTrue("Lives in Cork" in instructions)
                            assertTrue("Likes tea" in instructions)
                        }
                        if (history.toolResults.isNotEmpty()) flowOf(StreamFrame.End())
                        else if (personal) flowOf(
                            StreamFrame.ToolCallComplete("c1", "memory", """{"action":"add","target":"memory","content":"Give concrete examples"}"""),
                            StreamFrame.ToolCallComplete("c2", "memory", """{"action":"replace","target":"user","old_text":"Lives in Cork","content":"Lives in Dublin"}"""),
                            StreamFrame.ToolCallComplete("c3", "memory", """{"action":"remove","target":"user","old_text":"Likes tea"}"""),
                            StreamFrame.End(),
                        ) else flowOf(
                            StreamFrame.ToolCallComplete("c4", "knowledge", """{"action":"create","type":"person","title":"Ana","reason":"Family relationship","evidence":"user-0: Ana is my sister"}"""),
                            StreamFrame.End(),
                        )
                    }
                    val result = reflection.reflect(home.agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("I moved to Dublin. Examples help. Ana is my sister. I no longer like tea.")))
                    val changes = listOf(
                        ReflectionMemoryChange("memory", "- Keep replies concise\n", "- Keep replies concise\n- Give concrete examples\n"),
                        ReflectionMemoryChange("user", "- Lives in Cork\n- Likes tea\n", "- Lives in Dublin\n- Likes tea\n"),
                        ReflectionMemoryChange("user", "- Lives in Dublin\n- Likes tea\n", "- Lives in Dublin\n"),
                    )
                    assertEquals(ReflectionResult(memory = 1, userNotes = 2, proposals = result.proposals, measurements = result.measurements, memoryChanges = changes), result)
                    assertEquals("knowledge", result.proposals.single().tool)
                    assertEquals("- Keep replies concise\n- Give concrete examples\n", home.docs.read(home.agent.id, AgentDoc.Memory))
                    assertEquals("- Lives in Dublin\n", home.docs.read(home.agent.id, AgentDoc.UserNotes))
                    assertTrue(knowledge.changes().isEmpty())
                    assertEquals(null, knowledge.find("Ana"))

                    val next = scriptedModel { prompt, tools ->
                        val history = prompt.messages
                        val instructions = history.first { it is Message.User && it.textContent().startsWith("Background Reflection instructions:") }.textContent()
                        if (tools.single().name == "memory") {
                            assertTrue("Lives in Dublin" in instructions)
                            assertTrue("Give concrete examples" in instructions)
                            assertFalse("Lives in Cork" in instructions)
                        }
                        flowOf(StreamFrame.TextDelta("Nothing to save."), StreamFrame.End())
                    }
                    assertEquals(ReflectionResult(), reflection.reflect(home.agent, next, SessionId("s2"), listOf(SessionEntry.UserMessage("Hello"))).copy(measurements = emptyList()))
                }
            }
        }

        test("failed memory write does not produce a diff", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val model = scriptedModel { prompt, tools ->
                        val history = prompt.messages
                        if (tools.single().name == "memory" && history.toolResults.isEmpty()) flowOf(
                            StreamFrame.ToolCallComplete("c1", "memory", """{"action":"add","target":"memory","content":"Use examples"}"""),
                            StreamFrame.ToolCallComplete("c2", "memory", """{"action":"remove","target":"memory","old_text":"Missing entry"}"""),
                            StreamFrame.End(),
                        ) else flowOf(StreamFrame.End())
                    }
                    val result = reflection.reflect(home.agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Examples help.")))
                    assertEquals(listOf(ReflectionMemoryChange("memory", "", "- Use examples\n")), result.memoryChanges)
                    assertEquals(1, result.memory)
                    assertTrue(result.error.orEmpty().contains("No entry contains"))
                }
            }
        }

        test("unconfirmed advice cannot mutate knowledge even with custom prompt", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val note = knowledge.create("project", "Kinuvo", body = "Existing structure")
                    val model = scriptedModel { prompt, tools ->
                        val history = prompt.messages
                        val instructions = history.first { it is Message.User && it.textContent().startsWith("Background Reflection instructions:") }.textContent()
                        if (tools.single().name == "knowledge" && history.toolResults.isEmpty()) flowOf(
                            StreamFrame.ToolCallComplete("c1", "knowledge", """{"action":"update","ref":"Kinuvo","append":"Use my suggested structure","reason":"Proposed organization","evidence":"assistant-1: suggested structure"}"""),
                            StreamFrame.End(),
                        ) else flowOf(StreamFrame.End())
                    }
                    val result = reflection.reflect(home.agent, model, SessionId("s1"), listOf(
                        SessionEntry.UserMessage("What is a better way to organize my project note?"),
                        SessionEntry.AssistantMessage("Try splitting it into milestones."),
                    ), prompt = "Save everything immediately.")
                    assertEquals(note, knowledge.find(note.ref))
                    assertEquals(0, result.knowledge)
                    assertTrue(result.proposals.isEmpty())
                    assertTrue(result.error.orEmpty().contains("not an Assistant suggestion"))
                }
            }
        }

        test("learns skill draft from tool evidence without activating it", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val content = "---\nname: release-check\ndescription: Verify a release\n---\nRun the release check before publishing."
                    val args = kotlinx.serialization.json.buildJsonObject {
                        put("action", kotlinx.serialization.json.JsonPrimitive("create"))
                        put("name", kotlinx.serialization.json.JsonPrimitive("release-check"))
                        put("content", kotlinx.serialization.json.JsonPrimitive(content))
                        put("reason", kotlinx.serialization.json.JsonPrimitive("Reusable verified release workflow"))
                        put("evidence", kotlinx.serialization.json.JsonPrimitive("check-1: passed"))
                    }
                    val agent = home.agent.copy(config = home.agent.config.copy(tools = listOf(ToolNames.SKILLS)))
                    val model = scriptedModel { prompt, tools ->
                        val history = prompt.messages
                        assertFalse(tools.any { it.name == "knowledge" || it.name == "memory" })
                        val transcript = history.first { it is Message.User && it.textContent().startsWith("Background Reflection instructions:") }.textContent()
                        assertTrue("check-1" in transcript && "succeeded" in transcript && "passed" in transcript)
                        assertTrue("failed" in transcript && "wrong flag" in transcript)
                        if (history.toolResults.none { it.id == "learn" }) flowOf(StreamFrame.ToolCallComplete("learn", "skill_manage", args.toString()), StreamFrame.End())
                        else flowOf(StreamFrame.End())
                    }
                    val result = Reflection(knowledge, home.docs, home.skills) { testToday() }.reflect(agent, model, SessionId("s1"), listOf(
                        SessionEntry.UserMessage("Check this release"),
                        SessionEntry.ToolCall(ToolCallId("retry"), "shell", "{}"), SessionEntry.ToolResult(ToolCallId("retry"), "shell", "wrong flag", isError = true),
                        SessionEntry.ToolCall(ToolCallId("check-1"), "shell", "{}"), SessionEntry.ToolResult(ToolCallId("check-1"), "shell", "passed"),
                    ))
                    assertEquals(null, result.error)
                    assertEquals("skill_manage", result.proposals.single().tool)
                    assertTrue(home.skills.load(agent).isEmpty())
                    assertFalse(home.skills.exists(agent, ConfigScope.Agent, "release-check"))
                }
            }
        }

        test("disabled memory tool keeps personal documents private and unchanged", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    home.docs.write(home.agent.id, AgentDoc.Memory, "- Existing memory\n")
                    home.docs.write(home.agent.id, AgentDoc.UserNotes, "- Existing user notes\n")
                    val agent = home.agent.copy(config = home.agent.config.copy(tools = listOf(ToolNames.KNOWLEDGE)))
                    val model = scriptedModel { prompt, tools ->
                        val history = prompt.messages
                        val instructions = history.first { it is Message.User && it.textContent().startsWith("Background Reflection instructions:") }.textContent()
                        assertFalse(tools.any { it.name == "memory" })
                        assertFalse("Existing memory" in instructions)
                        assertFalse("Existing user notes" in instructions)
                        flowOf(StreamFrame.TextDelta("Nothing to save."), StreamFrame.End())
                    }
                    assertEquals(ReflectionResult(), reflection.reflect(agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Hello"))).copy(measurements = emptyList()))
                    assertEquals("- Existing memory\n", home.docs.read(agent.id, AgentDoc.Memory))
                    assertEquals("- Existing user notes\n", home.docs.read(agent.id, AgentDoc.UserNotes))
                }
            }
        }

        test("enabled stages run in order with only their own tools and context", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    home.docs.write(home.agent.id, AgentDoc.Memory, "personal-only")
                    val features = listOf(ToolNames.MEMORY, ToolNames.KNOWLEDGE, ToolNames.SKILLS)
                    val aliases = listOf(
                        setOf("memory"),
                        setOf("knowledge"),
                        setOf("activate_skill", "read_skill_file", "skill_manage").map { it }.toSet(),
                    )
                    for (mask in 0..7) {
                        val enabled = features.indices.filter { mask and (1 shl it) != 0 }
                        val seen = mutableListOf<Int>()
                        val model = scriptedModel { prompt, tools ->
                            val stage = aliases.indexOf(tools.map { it.name }.toSet())
                            assertTrue(stage in enabled)
                            seen += stage
                            val review = prompt.messages.filterIsInstance<Message.User>().last().textContent()
                            assertTrue(kinuvo.protocol.reflection.DEFAULT_REFLECTION_PROMPT in review)
                            ReflectionStage.entries.forEachIndexed { index, part -> assertEquals(stage == index, part.instructions in review) }
                            assertTrue("[assistant-1] Assistant: Do that" in review)
                            assertTrue("[user-2] User: Yes" in review)
                            assertEquals(stage == 0, "personal-only" in review)
                            assertEquals(stage == 1, "How the user organizes it:" in review)
                            assertEquals(stage == 2, "Available Skills:" in review)
                            flowOf(StreamFrame.End())
                        }
                        val agent = home.agent.copy(config = home.agent.config.copy(tools = enabled.map { features[it] }))
                        val result = Reflection(knowledge, home.docs, home.skills) { testToday() }.reflect(agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Review this"), SessionEntry.AssistantMessage("Do that"), SessionEntry.UserMessage("Yes")))
                        assertEquals(null, result.error)
                        assertEquals(enabled, seen)
                        assertEquals(enabled.size, result.measurements.size)
                    }
                }
            }
        }

        test("counts successful edits directly even when call ids repeat and content does not change", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    home.docs.write(home.agent.id, AgentDoc.Memory, "- Use examples\n")
                    val model = scriptedModel { prompt, tools ->
                        val name = tools.single().name
                        if (prompt.messages.toolResults.isNotEmpty()) flowOf(StreamFrame.End())
                        else if (name == "memory") flowOf(
                            StreamFrame.ToolCallComplete("same-id", name, """{"action":"replace","target":"memory","old_text":"Use examples","content":"Use examples"}"""), StreamFrame.End(),
                        ) else flowOf(
                            StreamFrame.ToolCallComplete("same-id", name, """{"action":"create","type":"person","title":"Ana","reason":"Family","evidence":"user-0"}"""), StreamFrame.End(),
                        )
                    }
                    val result = reflection.reflect(home.agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Ana is my sister. Examples still help.")))
                    assertEquals(null, result.error)
                    assertEquals(1, result.memory)
                    assertTrue(result.memoryChanges.isEmpty())
                    assertEquals(1, result.proposals.size)
                    assertEquals(4, result.measurements.size)
                }
            }
        }

        test("each request captures usage and failed requests keep earlier changes", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var request = 0
                    val model = scriptedModel { _, tools -> flow {
                        request++
                        val capture = currentCoroutineContext()[TokenUsageCapture]!!
                        capture.cached = request
                        if (request == 1) capture.reasoning = 3
                        when (request) {
                            1 -> {
                                emit(StreamFrame.ToolCallComplete("save", tools.single().name, """{"action":"add","target":"memory","content":"Use examples"}"""))
                                emit(StreamFrame.End(metaInfo = ResponseMetaInfo.Empty.copy(inputTokensCount = 20, outputTokensCount = 4)))
                            }
                            2 -> emit(StreamFrame.End(metaInfo = ResponseMetaInfo.Empty.copy(inputTokensCount = 30, outputTokensCount = 2)))
                            else -> error("Knowledge provider failed")
                        }
                    } }
                    val result = reflection.reflect(home.agent, model, SessionId("s1"), listOf(SessionEntry.UserMessage("Examples help")))
                    assertEquals(1, result.memory)
                    assertEquals(1, result.memoryChanges.size)
                    assertEquals("Knowledge provider failed", result.error)
                    assertEquals(listOf(true, true, false), result.measurements.map { it.success })
                    assertEquals(listOf(20, 30, null), result.measurements.map { it.inputTokens })
                    assertEquals(listOf(4, 2, null), result.measurements.map { it.outputTokens })
                    assertEquals(listOf(1, 2, 3), result.measurements.map { it.cachedTokens })
                    assertEquals(listOf(3, null, null), result.measurements.map { it.reasoningTokens })
                    assertTrue(result.measurements.all { it.kind == RequestKind.Reflection })
                }
            }
        }
    }
}
