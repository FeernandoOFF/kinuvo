package kinuvo.server.knowledge

import kinuvo.server.ServerException
import kinuvo.testing.testClock

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.reflect
import kinuvo.server.plugin.BodyEdit
import kinuvo.server.plugin.KnowledgeSource
import kinuvo.server.plugin.NoteEdit
import kinuvo.testing.harness.*
import ai.koog.prompt.message.Message

import ai.koog.prompt.streaming.StreamFrame
import kinuvo.server.TestHome
import kinuvo.server.store.FileKnowledgeChangeLog
import kinuvo.server.store.MarkdownKnowledgeSource
import kinuvo.server.plugin.readText
import kinuvo.server.plugin.writeAtomically
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.reflection.ReflectionResult
import kinuvo.protocol.knowledge.KnowledgeChange
import kinuvo.protocol.knowledge.KnowledgeError
import arrow.core.left
import arrow.core.right
import arrow.core.raise.either
import kinuvo.protocol.knowledge.KnowledgeSchema
import kinuvo.protocol.knowledge.Note
import kinuvo.protocol.knowledge.NoteProperty
import kinuvo.protocol.knowledge.NoteType
import kinuvo.protocol.session.SessionId
import kotlinx.datetime.LocalDate
import kotlinx.coroutines.flow.flowOf
import kotlinx.io.files.Path
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class KnowledgeTestFixture {
    val home = TestHome()
    val root = Path(home.files.home, "vault")
    val source = MarkdownKnowledgeSource(root)
    val now = 1_790_000_000_000L // 2026-09-21
    var conventions = ""
    val knowledge = Knowledge({ source }, FileKnowledgeChangeLog(home.files.knowledgeChanges), { conventions }, clock = { now })
}

val KnowledgeTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { KnowledgeTestFixture() } asContextForEach {
        test("creates notes in the users terms", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val cbre = knowledge.create("organization", "CBRE")
                    val ana = knowledge.create("person", "Ana García", mapOf("email" to "ana@example.com"), "Met at the viewing. Works at [[CBRE]].")
                    assertEquals("People/Ana García", ana.ref)
                    assertEquals("Met at the viewing. Works at [[${cbre.ref}|CBRE]].", ana.body)
                    val text = Path(root, "People", "Ana García.md").readText()
                    assertTrue("type: \"person\"\nemail: \"ana@example.com\"\n---\n\nMet at the viewing." in text, text)
                    assertEquals(ana, knowledge.find("ana garcía"))
                    assertEquals(listOf("People/Ana García"), knowledge.search("example.com").map { it.ref })
                    assertFailsWith<IllegalStateException> { knowledge.create("person", "Bob", body = "Knows [[Nobody]]") }
                }
            }
        }

        test("updates append under headings and link text", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    knowledge.create("organization", "CBRE")
                    knowledge.create("person", "Michelle", body = "## Work\n\n- Started in August\n\n## Family\n\nTwo kids.")
                    val note = knowledge.update("Michelle", set = mapOf("company" to "CBRE"), body = listOf(
                        BodyEdit.Append("- Promoted in October", under = "Work"),
                        BodyEdit.Link("august", "CBRE"),
                        BodyEdit.Append("Likes climbing.", under = "Hobbies"),
                    ))
                    assertEquals("## Work\n\n- Started in [[Organizations/CBRE|August]]\n- Promoted in October\n\n## Family\n\nTwo kids.\n\n## Hobbies\n\nLikes climbing.", note.body)
                    assertEquals("CBRE", note.properties["company"])
                    assertFailsWith<IllegalArgumentException> { knowledge.update("Michelle", body = listOf(BodyEdit.Link("Paris", "CBRE"))) }
                    assertNull(knowledge.update("Michelle", set = mapOf("company" to null)).properties["company"])
                }
            }
        }

        test("appends ignore headings in code fences") {
            with(it) {
                val body = "```markdown\n## Work\n```\n\n## Work\n\nExamples:\n\n~~~\n## Other\n~~~\n\n## Family\n\nTwo kids."
                val result = MarkdownBody.apply(body, listOf(BodyEdit.Append("Promoted.", "Work")))
                assertEquals(body.replace("~~~\n\n## Family", "~~~\n\nPromoted.\n\n## Family"), result)
            }
        }

        test("keeps frontmatter it doesnt change", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val file = Path(root, "People", "Ana.md")
                    writeAtomically(file, "---\ntype: person\ntags:\n- friend\ncreated: 2024-01-01\n# a comment\n---\n\nMy notes.\n")
                    knowledge.update("Ana", set = mapOf("email" to "ana@x.com", "created" to "2026-10-04"), body = listOf(BodyEdit.Append("Moved to Cork")))
                    assertEquals("---\ntype: person\ntags:\n- friend\ncreated: \"2026-10-04\"\n# a comment\nemail: \"ana@x.com\"\n---\n\nMy notes.\n\nMoved to Cork\n", file.readText())
                }
            }
        }

        test("obsidian lists and links in frontmatter are read", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    writeAtomically(Path(root, "People", "Ana.md"), "---\ntype: [[Person]]\ntags: [friend, work]\naliases:\n  - Ani\ncompany: [[Acme]]\nemployer: [[Acme, Inc]]\n---\nMet at a conference.\n")
                    val note = assertNotNull(source.read("People/Ana"))
                    assertEquals("Person", note.type)
                    assertEquals("friend, work", note.properties["tags"])
                    assertEquals("Ani", note.properties["aliases"])
                    assertEquals("[[Acme]]", note.properties["company"])
                    assertEquals("[[Acme, Inc]]", note.properties["employer"])
                }
            }
        }

        test("notes without any kinuvo frontmatter work", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    writeAtomically(Path(root, "Inbox", "Ideas.md"), "Write a book.\n")
                    val note = knowledge.update("Ideas", body = listOf(BodyEdit.Append("- Learn Portuguese")))
                    assertEquals("note", note.type)
                    assertEquals("Write a book.\n\n- Learn Portuguese", note.body)
                }
            }
        }

        test("property updates preserve the body and blank appends dont write", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val file = Path(root, "People", "Ana.md")
                    val body = "\nMy notes.  \n\n"
                    writeAtomically(file, "---\ntype: person\n---\n$body")
                    knowledge.update("Ana", set = mapOf("email" to "a@x.com"))
                    assertTrue(file.readText().endsWith("---\n$body"))
                    val before = file.readText()
                    assertFailsWith<IllegalArgumentException> { knowledge.update("Ana", body = listOf(BodyEdit.Append(" \n"))) }
                    assertFailsWith<IllegalArgumentException> { knowledge.update("Ana") }
                    assertEquals(before, file.readText())
                    assertEquals(1, knowledge.changes().size)
                    assertFailsWith<IllegalArgumentException> { MarkdownBody.apply("Hello", listOf(BodyEdit.Link("", "Ana"))) }
                    assertFailsWith<IllegalArgumentException> { MarkdownBody.apply("Hello [Ana](url)", listOf(BodyEdit.Link("Hello [Ana", "Ana"))) }
                }
            }
        }

        test("schema names resolve to keys and ambiguities are refused", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    var template: String? = null
                    val native = object : KnowledgeSource by source {
                        override fun snapshot(): KnowledgeSource = this
                        override suspend fun write(edit: NoteEdit) = source.write(edit).also { template = edit.template }
                        override suspend fun schema() = KnowledgeSchema(
                            listOf(NoteType("profile", "Human", templates = listOf("Contact"))),
                            listOf(NoteProperty("other", "email"), NoteProperty("email", "Address"), NoteProperty("one", "Status"), NoteProperty("two", "Status")),
                        )
                    }
                    val k = Knowledge({ native }, FileKnowledgeChangeLog(home.files.knowledgeChanges), clock = testClock)
                    val ana = k.create("Human", "Ana", mapOf("email" to "a@x.com"))
                    assertEquals("profile", ana.type)
                    assertEquals(mapOf("email" to "a@x.com"), ana.properties)
                    assertEquals(listOf(ana.ref), k.search("Ana", "Human").map { it.ref })
                    assertNull(k.find(ana.ref, "page"))
                    assertEquals(KnowledgeError.Ambiguous("Ambiguous name 'Status'; use its schema key"), assertFailsWith<ServerException> { k.update(ana.ref, set = mapOf("Status" to "Active")) }.error)
                    assertFailsWith<IllegalArgumentException> { k.update(ana.ref, set = mapOf("email" to "a", "Address" to "b")) }
                    assertFailsWith<IllegalArgumentException> { k.create("Unknown", "Sam") }
                    assertFailsWith<IllegalStateException> { k.create("Human", "Sam", template = "Meeting") }
                    k.create("Human", "Sam", template = "contact")
                    assertEquals("Contact", template)
                    writeAtomically(Path(root, "Other", "Ana.md"), "---\ntype: profile\n---\n")
                    assertEquals(KnowledgeError.Ambiguous("Several notes are titled 'Ana'; use a ref from search"), assertFailsWith<ServerException> { k.update("Ana", set = mapOf("email" to "other")) }.error)
                    assertEquals(2, k.changes().size)
                }
            }
        }

        test("update keeps the source that resolved the note", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val ana = knowledge.create("person", "Ana")
                    val other = MarkdownKnowledgeSource(Path(home.files.home, "other"))
                    var selected: KnowledgeSource = source
                    val switching = object : KnowledgeSource by source {
                        override fun snapshot(): KnowledgeSource = this
                        override suspend fun read(ref: String): Note? = source.read(ref).also { selected = other }
                    }
                    selected = switching
                    val k = Knowledge({ selected }, FileKnowledgeChangeLog(home.files.knowledgeChanges), clock = testClock)
                    k.update(ana.ref, body = listOf(BodyEdit.Append("Hello")))
                    assertEquals("Hello", source.read(ana.ref)!!.body)
                    assertNull(other.read(ana.ref))
                    assertEquals(source.scope, k.changes().first().scope)
                    assertEquals(KnowledgeError.Moved.left(), k.tryUndo(k.changes().first().id))

                    var folder = root
                    val dynamic = MarkdownKnowledgeSource { folder }
                    val captured = dynamic.snapshot()
                    folder = Path(home.files.home, "other")
                    assertEquals(source.scope, captured.scope)
                    assertEquals("Hello", captured.read(ana.ref)!!.body)
                }
            }
        }

        test("failed change log reverts the write and observers cant fail it", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val log = FileKnowledgeChangeLog(home.files.knowledgeChanges)
                    val failing = object : KnowledgeChangeLog by log {
                        override suspend fun add(change: KnowledgeChange) { error("Disk full") }
                    }
                    assertFailsWith<IllegalStateException> { Knowledge({ source }, failing, clock = testClock).create("person", "Ana") }
                    assertNull(source.read("People/Ana"))
                    knowledge.onChange { error("Observer failed") }
                    knowledge.create("person", "Ana")
                    assertEquals(1, knowledge.changes().size)
                }
            }
        }

        test("changes undo newest first", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    knowledge.create("person", "Sam")
                    knowledge.update("Sam", body = listOf(BodyEdit.Append("Likes chess")))
                    val (appended, created) = knowledge.changes()
                    assertEquals("Sam: Likes chess", appended.summary)
                    assertFailsWith<IllegalStateException> { knowledge.tryUndo(created.id) }
                    knowledge.tryUndo(appended.id)
                    assertEquals("", knowledge.find("Sam")!!.body)
                    knowledge.tryUndo(created.id)
                    assertNull(knowledge.find("Sam"))
                    assertTrue(knowledge.changes().all { it.undone })
                    assertEquals(appended.copy(undone = true).right(), knowledge.tryUndo(appended.id))
                    assertEquals(KnowledgeError.ChangeNotFound("missing").left(), knowledge.tryUndo("missing"))
                    assertNull(knowledge.find("Sam"))
                }
            }
        }

        test("change summaries drop markdown syntax", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    knowledge.create("person", "Sam")
                    knowledge.update("Sam", body = listOf(BodyEdit.Append("## Work\n- At [CBRE](https://cbre.com)")))
                    assertEquals("Sam: Work", knowledge.changes().first().summary)
                }
            }
        }

        test("undo can retry when only the log failed", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val log = FileKnowledgeChangeLog(home.files.knowledgeChanges)
                    var fail = true
                    val flaky = object : KnowledgeChangeLog by log {
                        override suspend fun markUndone(id: String) {
                            if (fail) { fail = false; error("Disk full") }
                            log.markUndone(id)
                        }
                    }
                    val k = Knowledge({ source }, flaky, clock = testClock)
                    k.create("person", "Ana")
                    k.update("Ana", body = listOf(BodyEdit.Append("Hello")))
                    val change = k.changes().first()
                    assertFailsWith<IllegalStateException> { k.tryUndo(change.id) }
                    assertEquals("", k.find("Ana")!!.body)
                    assertTrue(k.tryUndo(change.id).getOrNull()!!.undone)
                }
            }
        }

        test("tools take the users conventions and need approval to rewrite", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    conventions = "People go in person notes; facts under ## Timeline."
                    val plugin = KnowledgePlugin(knowledge)
                    val agent = home.agent.copy(config = home.agent.config.copy(tools = listOf("knowledge")))
                    assertTrue(conventions in plugin.instructions(agent)!!.body)
                    val tools = plugin.prepare(kinuvo.server.plugin.RunContext(agent, SessionId("s1")), activate = true).tools.associateBy { it.descriptor.name }
                    val tool = tools.getValue("knowledge")
                    tool.execute(buildJsonObject { put("action", "create"); put("type", "person"); put("title", "Ana"); put("set", """{"email":"a@x.com"}""") })
                    tool.execute(buildJsonObject { put("action", "update"); put("ref", "Ana"); put("append", "- Met at work"); put("under", "Timeline") })
                    assertTrue("## Timeline\n\n- Met at work" in tool.execute(buildJsonObject { put("action", "read"); put("ref", "Ana") }))
                    assertTrue("person (person)" in tool.execute(buildJsonObject { put("action", "schema") }))
                    val rewrite = tools.getValue("knowledge_rewrite")
                    assertEquals(kinuvo.protocol.approval.Risk.Medium, rewrite.risk)
                    rewrite.execute(buildJsonObject { put("ref", "Ana"); put("old", "Met at work"); put("new", "Met at the gym") })
                    assertEquals("## Timeline\n\n- Met at the gym", knowledge.find("Ana")!!.body)
                    assertEquals("s1", knowledge.changes().first().sessionId?.value)
                }
            }
        }

        test("reflection stages what the model picks", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val model = scriptedModel { prompt, tools ->
                        val instructions = prompt.messages.filterIsInstance<Message.System>().firstOrNull()?.textContent().orEmpty()
                        val history = prompt.messages
                        assertTrue("Today is 2026-10-04." in history.first { it is Message.User && it.textContent().startsWith("Background Reflection instructions:") }.textContent())
                        if (tools.single().name == "knowledge" && history.toolResults.isEmpty()) flowOf(
                            StreamFrame.ToolCallComplete("c1", "knowledge", """{"action":"create","type":"person","title":"Ana","set":"{\"relationship\":\"sister\"}","reason":"Family relationship","evidence":"user-0: sister Ana"}"""),
                            StreamFrame.End(),
                        ) else flowOf(StreamFrame.TextDelta("Saved Ana."), StreamFrame.End())
                    }
                    val entries = listOf(SessionEntry.UserMessage("My sister Ana is visiting"), SessionEntry.AssistantMessage("Nice!"))
                    val reflection = Reflection(knowledge, home.docs) { LocalDate(2026, 10, 4) }
                    val result = reflection.reflect(home.agent, model, SessionId("s1"), entries)
                    assertEquals(null, result.error)
                    assertEquals(1, result.proposals.size)
                    assertEquals(null, knowledge.find("Ana"))
                    assertEquals(ReflectionResult(), reflection.reflect(home.agent, model, SessionId("s1"), emptyList()))
                }
            }
        }
    }
}

private suspend fun Knowledge.tryUndo(id: String) = either { undo(id) }
