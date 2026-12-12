package kinuvo.server.store

import de.infix.testBalloon.framework.core.testSuite
import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope

import kinuvo.server.plugin.appendText
import kinuvo.server.plugin.exists
import kinuvo.server.plugin.readText
import kinuvo.server.plugin.writeAtomically
import kinuvo.server.TestHome
import kinuvo.sources.Sources
import kinuvo.sources.clockOf
import kinuvo.sources.system
import kinuvo.harness.builtin.activeHistory
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.withWrittenAt
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.SessionSettings
import kinuvo.protocol.session.ToolCallId
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.random.Random

private class FileStoreTestFixture {
    suspend fun assertMatchesFreshStore(home: TestHome, store: FileStore, ids: List<SessionId>) {
        val fresh = FileStore(home.files, Sources.system())
        assertEquals(fresh.sessions(home.agent.id), store.sessions(home.agent.id))
        ids.forEach {
            assertEquals(fresh.session(home.agent.id, it), store.session(home.agent.id, it))
            assertEquals(fresh.entries(home.agent.id, it).size, store.entryCount(home.agent.id, it))
        }
    }
}

val FileStoreTest by testSuite(testConfig = TestConfig.testScope(false)) {
    testFixture { FileStoreTestFixture() } asContextForEach {
        test("write times survive reload and replay while legacy entries stay unknown", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    var now = 100L
                    val store = FileStore(home.files, Sources.system().copy(clock = clockOf { now }))
                    val session = store.createSession(home.agent.id, "instructions")
                    val reply = SessionEntry.AssistantMessage("reply", "reply")
                    now = 200L
                    assertEquals(200L, store.appendAll(home.agent.id, session.id, listOf(reply)).single().writtenAt)
                    now = 300L
                    assertEquals(emptyList(), store.appendAll(home.agent.id, session.id, listOf(reply.copy(writtenAt = 999L))))
                    val file = Path(home.files.sessions(home.agent.id), "${session.id}.jsonl")
                    file.appendText("""{"type":"assistant","text":"legacy"}""" + "\n")
                    val reloaded = FileStore(home.files, Sources.system()).entries(home.agent.id, session.id)
                    assertEquals(listOf(100L, 200L, null), reloaded.map { it.writtenAt })
                }
            }
        }

        test("external batch is atomic idempotent and keeps concurrent details", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val store = home.store
                    val session = store.createSession(AgentId("external"), "")
                    assertEquals(false, home.files.config(AgentId("external")).exists())
                    assertEquals(listOf(home.agent.id), store.agents().map { it.id })
                    val user = SessionEntry.UserMessage("same", submissionId = "submission")
                    val reply = SessionEntry.AssistantMessage("reply", messageId = "reply")
                    val call = SessionEntry.ToolCall(ToolCallId("tool"), "read", "{}")
                    val result = SessionEntry.ToolResult(ToolCallId("tool"), "read", "done")
                    store.append(AgentId("external"), session.id, user)
                    val details = SessionEntry.Details("Renamed", true)
                    store.append(AgentId("external"), session.id, details)
                    val batch = listOf(user, call, result, reply)
                    assertEquals(listOf(call, result, reply), store.appendAll(AgentId("external"), session.id, batch).map { it.withWrittenAt(null) })
                    assertEquals(emptyList(), store.appendAll(AgentId("external"), session.id, batch).map { it.withWrittenAt(null) })
                    val saved = store.entries(AgentId("external"), session.id)
                    assertEquals(listOf(SessionEntry.Started(""), user, details, call, result, reply), saved.map { it.withWrittenAt(null) })
                    assertFailsWith<SessionCommitConflict> {
                        store.appendAll(AgentId("external"), session.id, listOf(SessionEntry.Notice("new", "gap", "gap"), reply.copy(text = "changed")))
                    }
                    assertEquals(saved, store.entries(AgentId("external"), session.id))
                    val notice = SessionEntry.Notice("notice", "gap", "Missing history", draft = listOf(reply))
                    store.appendAll(AgentId("external"), session.id, listOf(notice))
                    assertEquals(listOf(user, call, result, reply), store.entries(AgentId("external"), session.id).activeHistory().map { it.withWrittenAt(null) })
                    assertEquals("Renamed", store.session(AgentId("external"), session.id).title)
                    assertFailsWith<IllegalArgumentException> { store.entries(home.agent.id, session.id) }
                }
            }
        }

        test("corrupt records fail without dropping or overwriting history", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val session = home.store.createSession(home.agent.id, "")
                    val file = Path(home.files.sessions(home.agent.id), "${session.id}.jsonl")
                    file.appendText("{\"type\":")
                    val torn = file.readText()
                    val failure = assertFailsWith<CorruptSession> { home.store.session(home.agent.id, session.id) }
                    assertEquals(true, failure.trailing)
                    assertFailsWith<CorruptSession> { home.store.appendAll(home.agent.id, session.id, listOf(SessionEntry.AssistantMessage("reply", "reply"))) }
                    assertEquals(torn, file.readText())
                    file.appendText("\n{\"type\":\"user\",\"text\":\"after\"}\n")
                    assertEquals(false, assertFailsWith<CorruptSession> { home.store.entries(home.agent.id, session.id) }.trailing)
                }
            }
        }

        test("entries from a newer Server survive rewrites", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val session = home.store.createSession(home.agent.id, "")
                    val file = Path(home.files.sessions(home.agent.id), "${session.id}.jsonl")
                    val future = """{"type":"future_entry","runId":"r","nested":{"a":[1]},"writtenAt":5}"""
                    if (!file.readText().let { it.isEmpty() || it.endsWith("\n") }) file.appendText("\n")
                    file.appendText("$future\n")
                    home.store.appendAll(home.agent.id, session.id, listOf(SessionEntry.AssistantMessage("reply", "reply")))
                    val count = home.store.entries(home.agent.id, session.id).size
                    home.store.truncate(home.agent.id, session.id, count - 1)
                    val kept = file.readText().lines().filter { it.isNotBlank() }.map { Json.parseToJsonElement(it) }
                    assertEquals(Json.parseToJsonElement(future), kept.last())
                    assertIs<SessionEntry.Unknown>(home.store.entries(home.agent.id, session.id).last())
                }
            }
        }

        test("every session path rejects unsafe owners and ids", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val store = TestHome().store
                    assertFailsWith<IllegalArgumentException> { store.sessions(AgentId("../outside")) }
                    assertFailsWith<IllegalArgumentException> { store.createSession(AgentId("../outside"), "") }
                    assertFailsWith<IllegalArgumentException> { store.session(AgentId("../outside"), SessionId("safe")) }
                    assertFailsWith<IllegalArgumentException> { store.appendAll(AgentId("../outside"), SessionId("safe"), emptyList()) }
                    assertFailsWith<IllegalArgumentException> { store.deleteSession(AgentId("../outside"), SessionId("safe")) }
                    assertFailsWith<IllegalArgumentException> { store.truncate(AgentId("safe"), SessionId("../outside"), 0) }
                }
            }
        }

        test("uuid legacy ids have no fabricated date", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val id = "b55ae592-d468-49ad-ac8b-14a79c1db576"
                    home.store.append(AgentId("external"), SessionId(id), SessionEntry.Started(""))
                    assertEquals(null, home.store.session(AgentId("external"), SessionId(id)).createdAt)
                    assertEquals(0L, home.store.sessions(AgentId("external")).single().legacyOrder)
                }
            }
        }

        test("obsolete compactions do not make sessions unloadable", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val session = home.store.createSession(home.agent.id, "instructions")
                    val file = Path(home.files.sessions(home.agent.id), "${session.id}.jsonl")
                    file.appendText("""{"type":"compaction","summary":"old","keepFrom":2,"activations":[],"user":null}""" + "\n")
                    file.appendText("""{"type":"compaction","futureField":true}""" + "\n")
                    home.store.append(home.agent.id, session.id, SessionEntry.UserMessage("next"))
                    val entries = home.store.entries(home.agent.id, session.id)
                    assertEquals(4, entries.size)
                    assertEquals(listOf(SessionEntry.UserMessage("next")), entries.activeHistory().map { it.withWrittenAt(null) })
                }
            }
        }

        test("new session never reuses an id taken by another agent", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val other = home.store.createAgent("other")
                    val suffixes = ArrayDeque(listOf(0x1234, 0x1234, 0x5678, 0x5678, 0x9abc))
                    val random = object : Random() {
                        override fun nextBits(bitCount: Int) = 0
                        override fun nextInt(from: Int, until: Int) = suffixes.removeFirst()
                    }
                    val store = FileStore(home.files, Sources.system().copy(clock = clockOf { 1_700_000_000_000L }, random = random))
                    val first = store.createSession(other.id, "instructions")
                    val second = store.createSession(home.agent.id, "instructions")
                    val third = store.createSession(home.agent.id, "instructions")
                    assertTrue(first.id.value.endsWith("-1234"))
                    assertEquals(first.id.value.dropLast(4) + "5678", second.id.value)
                    assertEquals(first.id.value.dropLast(4) + "9abc", third.id.value)
                    assertEquals(setOf(second.id, third.id), store.sessions(home.agent.id).map { it.id }.toSet())
                    assertEquals(listOf(first.id), store.sessions(other.id).map { it.id })
                }
            }
        }

        test("routine session joins the chats once it reports or the user joins in", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val routine = kinuvo.protocol.routine.RoutineRef("watch", "Watch")
                    val quiet = home.store.createSession(home.agent.id, "instructions", routine)
                    home.store.append(home.agent.id, quiet.id, SessionEntry.Outcome(report = false))
                    assertEquals(false, home.store.session(home.agent.id, quiet.id).inChats)
                    home.store.append(home.agent.id, quiet.id, SessionEntry.UserMessage("what changed?"))
                    assertEquals(true, home.store.session(home.agent.id, quiet.id).inChats)
                    val reported = home.store.createSession(home.agent.id, "instructions", routine)
                    home.store.append(home.agent.id, reported.id, SessionEntry.UserMessage("Check", routine))
                    assertEquals(false, home.store.session(home.agent.id, reported.id).inChats)
                    home.store.append(home.agent.id, reported.id, SessionEntry.Outcome(report = true, summary = "Something changed"))
                    assertEquals(true, home.store.session(home.agent.id, reported.id).inChats)
                    home.store.truncate(home.agent.id, reported.id, 2)
                    assertEquals(false, home.store.session(home.agent.id, reported.id).inChats)
                }
            }
        }

        test("task run is titled by its task", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val session = home.store.createSession(home.agent.id, "instructions")
                    home.store.append(home.agent.id, session.id, SessionEntry.UserMessage(kinuvo.protocol.session.taskPrompt("t1", "Renew passport") + "\nDue: 2026-10-09"))
                    val info = home.store.session(home.agent.id, session.id)
                    assertEquals("Renew passport", info.title)
                    assertEquals("t1", info.task)
                }
            }
        }

        test("bootstraps default agent") {
            with(it) {
                val agent = TestHome().agent
                assertEquals("default", agent.id.value)
                assertEquals("Kinuvo", agent.name)
                assertEquals("codex", agent.config.provider)
            }
        }

        test("clones settings but not memory", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    home.docs.write(AgentId("default"), kinuvo.harness.AgentDoc.Memory, "- secret")
                    writeAtomically(Path(home.files.skills(AgentId("default")), "notes", "SKILL.md"), "x")
                    val clone = home.store.createAgent("work", home.agent)
                    assertEquals("Kinuvo", clone.name)
                    assertEquals("", home.docs.read(AgentId("work"), kinuvo.harness.AgentDoc.Memory))
                    assertEquals("x", Path(home.files.skills(AgentId("work")), "notes", "SKILL.md").readText())
                }
            }
        }

        test("deletes an agent", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val agent = home.store.createAgent("work")
                    home.store.deleteAgent(agent)
                    assertEquals(false, home.files.agent(AgentId("work")).exists())
                }
            }
        }

        test("rejects session path traversal", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val agent = home.agent
                    val outside = Path(home.files.agent(agent.id), "outside.jsonl")
                    assertFailsWith<IllegalArgumentException> { home.store.entries(agent.id, SessionId("../outside")) }
                    assertFailsWith<IllegalArgumentException> { home.store.append(agent.id, SessionId("../outside"), SessionEntry.UserMessage("unsafe")) }
                    assertEquals(false, outside.exists())
                }
            }
        }

        test("round trips session entries", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val store = home.store
                    val agent = home.agent
                    val session = store.createSession(agent.id, "be nice")
                    store.append(agent.id, session.id, SessionEntry.UserMessage("hello there"))
                    store.append(agent.id, session.id, SessionEntry.ToolCall(ToolCallId("c1"), "memory", """{"a":1}"""))

                    assertEquals(
                        listOf(
                            SessionEntry.Started("be nice"),
                            SessionEntry.UserMessage("hello there"),
                            SessionEntry.ToolCall(ToolCallId("c1"), "memory", """{"a":1}"""),
                        ),
                        store.entries(agent.id, session.id).map { it.withWrittenAt(null) },
                    )
                    assertEquals("hello there", store.sessions(agent.id).single().title)
                    store.truncate(agent.id, session.id, 1)
                    assertEquals(listOf(SessionEntry.Started("be nice")), store.entries(agent.id, session.id).map { it.withWrittenAt(null) })
                }
            }
        }

        test("cached summaries follow every write path", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val store = home.store
                    val agent = home.agent.id
                    val first = store.createSession(agent, "").id
                    val second = store.createSession(agent, "").id
                    assertMatchesFreshStore(home, store, listOf(first, second))
                    store.append(agent, first, SessionEntry.UserMessage("Hello there"))
                    store.append(agent, first, SessionEntry.Settings(SessionSettings(model = "m")))
                    store.append(agent, first, SessionEntry.Details("Named", true))
                    assertMatchesFreshStore(home, store, listOf(first, second))
                    store.appendAll(agent, second, listOf(SessionEntry.UserMessage("Other", submissionId = "s"), SessionEntry.AssistantMessage("r", "r")))
                    assertMatchesFreshStore(home, store, listOf(first, second))
                    store.truncate(agent, first, 2)
                    assertMatchesFreshStore(home, store, listOf(first, second))
                    assertEquals(2, store.entryCount(agent, first))
                    store.deleteSession(agent, second)
                    assertEquals(listOf(first), store.sessions(agent).map { it.id })
                    assertEquals(0, store.entryCount(agent, second))
                    assertMatchesFreshStore(home, store, listOf(first))
                }
            }
        }

        test("edits made behind the store are seen", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val store = home.store
                    val agent = home.agent.id
                    val kept = store.createSession(agent, "").id
                    val removed = store.createSession(agent, "").id
                    store.append(agent, kept, SessionEntry.UserMessage("Original"))
                    assertEquals("Original", store.session(agent, kept).title)
                    assertEquals(2, store.entryCount(agent, kept))
                    val file = Path(home.files.sessions(agent), "$kept.jsonl")
                    file.appendText("""{"type":"details","title":"Edited by hand","favorite":true}""" + "\n")
                    assertEquals("Edited by hand", store.session(agent, kept).title)
                    assertEquals(3, store.entryCount(agent, kept))
                    writeAtomically(file, """{"type":"started","instructions":"restored"}""" + "\n")
                    assertEquals(1, store.entryCount(agent, kept))
                    assertEquals("New session", store.session(agent, kept).title)
                    SystemFileSystem.delete(Path(home.files.sessions(agent), "$removed.jsonl"))
                    assertEquals(0, store.entryCount(agent, removed))
                    assertEquals(listOf(kept), store.sessions(agent).map { it.id })
                    assertMatchesFreshStore(home, store, listOf(kept))
                }
            }
        }

        test("corrupt files are never cached and heal when fixed", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val store = home.store
                    val agent = home.agent.id
                    val id = store.createSession(agent, "").id
                    store.append(agent, id, SessionEntry.UserMessage("fine"))
                    assertEquals(2, store.entryCount(agent, id))
                    val file = Path(home.files.sessions(agent), "$id.jsonl")
                    file.appendText("{\"type\":")
                    assertEquals(true, assertFailsWith<CorruptSession> { store.entryCount(agent, id) }.trailing)
                    assertFailsWith<CorruptSession> { store.session(agent, id) }
                    assertFailsWith<CorruptSession> { store.append(agent, id, SessionEntry.UserMessage("more")) }
                    file.appendText("\n")
                    assertEquals(false, assertFailsWith<CorruptSession> { store.entryCount(agent, id) }.trailing)
                    writeAtomically(file, """{"type":"user","text":"fine"}""" + "\n")
                    assertEquals(1, store.entryCount(agent, id))
                }
            }
        }

        test("append after an unterminated valid line starts a new line", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val store = home.store
                    val agent = home.agent.id
                    val id = store.createSession(agent, "").id
                    val file = Path(home.files.sessions(agent), "$id.jsonl")
                    writeAtomically(file, """{"type":"user","text":"no newline"}""")
                    assertEquals(1, store.entryCount(agent, id))
                    store.append(agent, id, SessionEntry.UserMessage("next"))
                    store.append(agent, id, SessionEntry.UserMessage("last"))
                    assertEquals(listOf("no newline", "next", "last"), FileStore(home.files, Sources.system()).entries(agent, id).map { (it as SessionEntry.UserMessage).text })
                    assertEquals(3, store.entryCount(agent, id))
                }
            }
        }

        test("another agents session still fails and nothing is read twice", testConfig = TestConfig.testScope(true)) {
            with(it) {
                with(it.testScope) {
                    val home = TestHome()
                    val store = home.store
                    val other = store.createAgent("other")
                    val id = store.createSession(home.agent.id, "").id
                    assertFailsWith<IllegalArgumentException> { store.entryCount(other.id, id) }
                    assertFailsWith<IllegalArgumentException> { store.append(other.id, id, SessionEntry.UserMessage("x")) }
                    store.append(home.agent.id, id, SessionEntry.UserMessage("x"))
                    val before = store.transcriptReads
                    repeat(50) {
                        store.entryCount(home.agent.id, id)
                        store.session(home.agent.id, id)
                        store.append(home.agent.id, id, SessionEntry.AssistantMessage("a$it", "a$it"))
                    }
                    repeat(3) { store.sessions(home.agent.id) }
                    assertEquals(before, store.transcriptReads)
                    assertEquals(52, store.entryCount(home.agent.id, id))
                    assertFalse(FileStore(home.files, Sources.system()).entries(home.agent.id, id).isEmpty())
                }
            }
        }
    }
}
