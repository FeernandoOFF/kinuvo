package kinuvo.server.jvm

import arrow.core.left
import kinuvo.protocol.knowledge.KnowledgeError
import kinuvo.sources.system
import kinuvo.sources.Sources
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
import kinuvo.server.store.knowledgeConfig
import kinuvo.client.KinuvoClient
import kinuvo.protocol.knowledge.KnowledgeChangeRef
import kinuvo.protocol.knowledge.KnowledgeChangesParams
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.knowledge.KnowledgeOperations
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kinuvo.server.SessionLog
import kinuvo.server.providers.ModelProviders

private val systemSources = Sources.system()

private class ReflectorTestFixture {
    val temporaryDirectories = TemporaryDirectories()

    fun deleteTemporaryDirectories() = temporaryDirectories.close()

    val home = temporaryDirectories.create("harness-reflector").toFile()
    var reflections = 0
    val instructionsSeen = mutableListOf<String>()
    val toolDescriptions = mutableListOf<String>()
    val model = scriptedModel { prompt, tools ->
        val instructions = prompt.messages.filterIsInstance<Message.System>().firstOrNull()?.textContent().orEmpty()
        val history = prompt.messages
        val review = history.filterIsInstance<Message.User>().lastOrNull { it.textContent().startsWith("Background Reflection instructions:") }?.textContent()
        instructionsSeen += review?.removePrefix("Background Reflection instructions:\n") ?: instructions
        tools.firstOrNull { it.name == "knowledge" }?.let { toolDescriptions += it.description }
        when {
            review == null || "Perform only the Knowledge stage." !in review -> flowOf(StreamFrame.TextDelta("Nice!"), StreamFrame.End())
            history.dropWhile { it !is Message.User || it.textContent() != review }.toolResults.isNotEmpty() -> flowOf(StreamFrame.TextDelta("Saved."), StreamFrame.End())
            else -> {
                reflections++
                flowOf(StreamFrame.ToolCallComplete("c$reflections", "knowledge", """{"action":"create","type":"person","title":"Ana","set":"{\"relationship\":\"sister\"}","reason":"Family","evidence":"${Regex("\\[(user-\\d+)\\] User:").find(review)?.groupValues?.get(1)}"}"""), StreamFrame.End())
            }
        }
    }
    val harness = JvmAgentRuntime(home = Path(home.path), providers = ModelProviders.of(CodexProvider(CodexAuth(systemSources, PrivateFile(Path(home.path, "none.json"))))), modelFactory = { model }, sources = systemSources)
}

val ReflectorTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { ReflectorTestFixture() } closeWith { deleteTemporaryDirectories() } asContextForEach {
        test("knowledge settings keep keys private") {
            with(it) {
                val s = kinuvo.protocol.knowledge.KnowledgeSettings(provider = "anytype", options = mapOf("apiKey" to "secret-key", "space" to "space-1"))
                val saved = harness.saveKnowledge(s)
                assertEquals(kinuvo.protocol.knowledge.KnowledgeSettings.SECRET, saved.settings.options["apiKey"])
                assertEquals("space-1", saved.settings.options["space"])
                harness.saveKnowledge(saved.settings.copy(options = saved.settings.options + ("space" to "space-2")))
                val yaml = File(home, "config.yaml").readText()
                assertTrue("secret-key" in yaml)
                assertTrue("space-2" in yaml)
                assertTrue(runCatching { harness.saveKnowledge(s.copy(options = emptyMap())) }.isFailure)
            }
        }

        test("tests knowledge settings without saving them") {
            with(it) {
                val folder = File(home, "vault").path
                val ok = harness.testKnowledge(kinuvo.protocol.knowledge.KnowledgeSettings(folder))
                assertTrue(ok.error == null && "types" in ok.summary!!, "$ok")
                val bad = harness.testKnowledge(kinuvo.protocol.knowledge.KnowledgeSettings(provider = "anytype", options = mapOf("space" to "s")))
                assertTrue("API key" in bad.error!!, "$bad")
                assertEquals(null, harness.files.knowledgeConfig().path)
            }
        }

        test("knowledge settings show secret references") {
            with(it) {
                val reference = "\${pass://Kinuvo/Anytype/api key}"
                val s = kinuvo.protocol.knowledge.KnowledgeSettings(provider = "anytype", options = mapOf("apiKey" to reference, "space" to "space-1"))
                assertEquals(reference, harness.saveKnowledge(s).settings.options["apiKey"])
            }
        }

        test("conventions are per provider and reach agents and reflection") {
            with(it) {
                val agent = harness.store.agents().single()
                val session = harness.newSession(agent)
                val conventions = "People are person notes.\nAdd dated facts under ## Timeline."
                val saved = harness.saveKnowledge(kinuvo.protocol.knowledge.KnowledgeSettings(conventions = mapOf("markdown" to conventions, "anytype" to "Humans are profile.")))
                assertEquals(conventions, saved.settings.conventions["markdown"])
                assertEquals(conventions + "\n", File(home, "conventions/markdown.md").readText())
                assertTrue(conventions !in harness.store.entries(agent.id, harness.newSession(agent).id).filterIsInstance<SessionEntry.Started>().single().instructions)
                harness.reflect(agent, SessionId("s1"), listOf(SessionEntry.UserMessage("My sister Ana is visiting")))
                assertTrue(instructionsSeen.any { it.startsWith(kinuvo.protocol.reflection.DEFAULT_REFLECTION_PROMPT) && conventions in it && "Humans are profile." !in it })
                harness.composer.runner(agent, session.id).run(session.id, "Hello").collect {}
                assertTrue(conventions !in toolDescriptions.last())
                assertTrue(harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.Context>().any { conventions in it.content })
            }
        }

        test("reflection prompt is saved applied and reset without restart") {
            with(it) {
                val agent = harness.store.agents().single()
                val initial = harness.knowledgeSetup().settings
                assertEquals(null, initial.reflectionPrompt)
                val custom = "Save durable preferences in User Notes. Keep Memory concise."
                val settings = initial.copy(reflectionPrompt = custom, conventions = mapOf("markdown" to "People are person notes."))
                assertEquals(custom, harness.saveKnowledge(settings).settings.reflectionPrompt)
                assertEquals(custom, harness.files.knowledgeConfig().reflectionPrompt)
                harness.docs.write(agent.id, kinuvo.harness.AgentDoc.Memory, "- Use concrete examples\n")
                harness.reflect(agent, SessionId("s1"), listOf(SessionEntry.UserMessage("I prefer concise replies")))
                val instructions = instructionsSeen.last()
                assertTrue(instructions.startsWith(custom))
                assertTrue(instructionsSeen.any { "People are person notes." in it })
                assertTrue(instructionsSeen.any { "Use concrete examples" in it })
                assertTrue(instructionsSeen.any { "Current User Notes:" in it })
                assertTrue("Today is " in instructions)
                assertTrue(instructionsSeen.any { "person" in it })

                val reset = harness.saveKnowledge(settings.copy(reflectionPrompt = kinuvo.protocol.reflection.DEFAULT_REFLECTION_PROMPT))
                assertEquals(null, reset.settings.reflectionPrompt)
                assertEquals(null, harness.files.knowledgeConfig().reflectionPrompt)
                harness.reflect(agent, SessionId("s2"), listOf(SessionEntry.UserMessage("My sister Ana is visiting")))
                assertTrue(instructionsSeen.last().startsWith(kinuvo.protocol.reflection.DEFAULT_REFLECTION_PROMPT))
                assertEquals(null, harness.saveKnowledge(settings.copy(reflectionPrompt = "  ")).settings.reflectionPrompt)
            }
        }

        test("reflects only on whats new") {
            with(it) {
                val agent = harness.store.agents().single()
                val reflector = Reflector(harness, CoroutineScope(Dispatchers.Default), busy = { false })
                val session = harness.newSession(agent)
                harness.composer.runner(agent, session.id).run(session.id, "My sister Ana is visiting").collect {}

                assertEquals(0, reflector.reflect(agent, session.id))
                assertEquals(0, reflector.reflect(agent, session.id))
                assertEquals(1, reflections)
                val proposal = harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.Reflection>().single().result.proposals.single()
                assertEquals(null, harness.knowledge.find("Ana"))
                ReflectionReview(harness).respond(agent, session.id, proposal.id, true)
                assertEquals("sister", harness.knowledge.find("Ana")!!.properties["relationship"])
                assertTrue(harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.Context>().any { "## Knowledge" in it.content })
            }
        }

        test("a message that got no reply waits for one") {
            with(it) {
                val agent = harness.store.agents().single()
                val session = harness.newSession(agent)
                harness.store.append(agent.id, session.id, SessionEntry.UserMessage("My sister Ana is visiting"))
                Reflector(harness, CoroutineScope(Dispatchers.Default), busy = { false }).reflect(agent, session.id)
                assertEquals(0, reflections)
                assertTrue(harness.store.entries(agent.id, session.id).none { it is SessionEntry.Reflection })
            }
        }

        test("persists drafts before advancing reflection progress") {
            with(it) {
                val agent = harness.store.agents().single()
                val session = harness.newSession(agent)
                harness.composer.runner(agent, session.id).run(session.id, "My sister Ana is visiting").collect {}
                var delivered = false
                harness.log.subscribe(agent.id, session.id, null, 100, SessionLog.Subscriber { update ->
                    val change = update.change as? kinuvo.protocol.session.SessionChange.Entry
                    if (change?.entry is SessionEntry.Reflection) {
                        assertTrue(!File(home, "reflections.json").exists())
                        delivered = true
                    }
                    true
                })
                val reflector = Reflector(harness, CoroutineScope(Dispatchers.Default), busy = { false })
                reflector.reflect(agent, session.id)
                assertTrue(delivered)
                assertTrue(File(home, "reflections.json").exists())
                assertEquals(1, harness.store.entries(agent.id, session.id).filterIsInstance<SessionEntry.Reflection>().single().result.proposals.size)
            }
        }

        test("clients review and undo changes") {
            with(it) {
                val server = JvmServerHost(harness)
                val port = server.start("127.0.0.1", 0)
                try {
                    withTimeout(30_000) {
                        val client = KinuvoClient("http://127.0.0.1:$port", "desk", pairingCode = server.auth.currentPairingCode())
                        client.connect()
                        harness.knowledge.create("person", "Sam")
                        val change = client.call(KnowledgeOperations.Changes, KnowledgeChangesParams()).single()
                        assertEquals("People/Sam", client.call(KnowledgeOperations.GetNote, kinuvo.protocol.knowledge.NoteRef("sam")).ref)
                        assertTrue(client.call(KnowledgeOperations.Undo, KnowledgeChangeRef(change.id)).undone)
                        assertTrue(client.call(KnowledgeOperations.Search, kinuvo.protocol.knowledge.KnowledgeSearchParams("Sam")).isEmpty())
                        client.close()
                    }
                } finally {
                    server.stop()
                }
            }
        }

        test("settings are validated and applied") {
            with(it) {
                val folder = File(home, "vault/Kinuvo").path
                assertEquals(folder, harness.saveKnowledge(kinuvo.protocol.knowledge.KnowledgeSettings(folder, reflection = false)).folder)
                harness.knowledge.create("person", "Sam")
                assertTrue(File(folder, "People/Sam.md").isFile)
                assertTrue(!harness.reflects(harness.store.agents().single()))
                assertEquals(KnowledgeError.InvalidSettings("Give an absolute folder, or one starting with ~/").left(), harness.trySaveKnowledge(kinuvo.protocol.knowledge.KnowledgeSettings("relative/dir")))
                val before = harness.knowledgeSetup()
                assertTrue(runCatching { harness.saveKnowledge(kinuvo.protocol.knowledge.KnowledgeSettings(conventions = mapOf("unknown" to "Text"))) }.isFailure)
                assertEquals(before, harness.knowledgeSetup())

                val saved = harness.saveTasks(kinuvo.protocol.board.TasksSettings(lists = mapOf("Inbox" to "default"), startBeforeDays = 7))
                assertEquals(7, saved.settings.startBeforeDays)
                assertEquals("default", harness.tasks.lists().single().agentId?.value)
                assertEquals(kinuvo.protocol.board.TaskError.Invalid("API token is required").left(), harness.trySaveTasks(kinuvo.protocol.board.TasksSettings(provider = "todoist")).map { })
                assertEquals(kinuvo.protocol.board.TaskError.NoProvider("nope", harness.tasks.providers.map { it.id }).left(), harness.trySaveTasks(kinuvo.protocol.board.TasksSettings(provider = "nope")).map { })
                assertEquals(kinuvo.protocol.board.TaskError.NoAgent("ghost").left(), harness.trySaveTasks(kinuvo.protocol.board.TasksSettings(lists = mapOf("Inbox" to "ghost"))).map { })
                harness.saveTasks(kinuvo.protocol.board.TasksSettings(lists = mapOf("Inbox" to "")))
                assertEquals(null, harness.tasks.lists().single().agentId)
            }
        }
    }
}
