package kinuvo.protocol.execution

import de.infix.testBalloon.framework.core.testSuite

import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.ProtocolJson
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.Question
import kinuvo.protocol.approval.Risk
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.LiveState
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionInfo
import kinuvo.protocol.session.SessionOrder
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.session.identity
import kinuvo.protocol.session.withWrittenAt
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.ToolCallId
import kotlin.test.*

val ExecutionContractsTest by testSuite {
    test("connections keep their serial names") {
        assertEquals("""{"type":"builtin"}""", ProtocolJson.encodeToString(ExecutionConnection.serializer(), ExecutionConnection.BuiltIn))
        assertEquals(ExecutionConnection.Acp(listOf("agent")), ProtocolJson.decodeFromString(ExecutionConnection.serializer(), """{"type":"kinuvo.protocol.ExecutionConnection.Acp","command":["agent"]}"""))
        assertEquals(ExecutionConnection.Remote("source"), ProtocolJson.decodeFromString(ExecutionConnection.serializer(), """{"type":"kinuvo.protocol.ExecutionConnection.Remote","serverId":"source"}"""))
        assertEquals(ExecutionConnection.ClaudeCode("claude", "haiku"), ProtocolJson.decodeFromString(ExecutionConnection.serializer(), """{"type":"claude-code","executable":"claude","model":"haiku"}"""))
        assertEquals(ExecutionConnection.ClaudeCode(), ProtocolJson.decodeFromString(ExecutionConnection.serializer(), """{"type":"claude-code"}"""))
        assertEquals(ExecutionConnection.Codex("codex", "gpt-6-luna"), ProtocolJson.decodeFromString(ExecutionConnection.serializer(), """{"type":"codex","executable":"codex","model":"gpt-6-luna"}"""))
        assertEquals(ExecutionConnection.Codex(), ProtocolJson.decodeFromString(ExecutionConnection.serializer(), """{"type":"codex"}"""))
    }

    test("context handoffs and harness options are additive") {
        val handoff = SessionEntry.ContextHandoff("h", "codex", "Codex", resumed = false, itemCount = 3, fromSeq = 2, toSeq = 9, omittedCount = 4)
        val json = ProtocolJson.encodeToString(SessionEntry.serializer(), handoff)
        assertTrue(""""type":"context_handoff"""" in json)
        assertEquals(handoff, ProtocolJson.decodeFromString(SessionEntry.serializer(), json))
        assertEquals(kinuvo.protocol.session.SessionEntryIdentity("context_handoff", "h"), handoff.identity())
        assertEquals(5L, handoff.withWrittenAt(5L).writtenAt)
        assertEquals(ExecutionCapabilities(resume = true), ProtocolJson.decodeFromString(ExecutionCapabilities.serializer(), """{"resume":true}"""))
        val option = HarnessConfigOption("mode", "Mode", HarnessOptionCategory.MODE, listOf(HarnessOptionValue("default", "Manual")), "default")
        assertEquals(option, ProtocolJson.decodeFromString(HarnessConfigOption.serializer(), ProtocolJson.encodeToString(HarnessConfigOption.serializer(), option)))
    }

    test("entry types from a newer Server read as Unknown and write back unchanged") {
        val raw = """{"type":"run_paused","runId":"r","nested":{"a":[1,2]},"writtenAt":7}"""
        val entry = ProtocolJson.decodeFromString(SessionEntry.serializer(), raw)
        assertIs<SessionEntry.Unknown>(entry)
        assertEquals("run_paused" to 7L, entry.kind to entry.writtenAt)
        assertEquals(ProtocolJson.parseToJsonElement(raw), ProtocolJson.parseToJsonElement(ProtocolJson.encodeToString(SessionEntry.serializer(), entry)))
        assertEquals(9L, entry.withWrittenAt(9L).writtenAt)
        val list = kotlinx.serialization.builtins.ListSerializer(SessionEntry.serializer())
        val entries = ProtocolJson.decodeFromString(list, """[{"type":"user","text":"hi"},{"type":"future","x":{"y":1}},{"type":"assistant","text":"yo"}]""")
        assertEquals(SessionEntry.UserMessage("hi"), entries[0])
        assertEquals("future", (entries[1] as SessionEntry.Unknown).kind)
        assertEquals(entries, ProtocolJson.decodeFromString(list, ProtocolJson.encodeToString(list, entries)))
        assertFails { ProtocolJson.decodeFromString(SessionEntry.serializer(), """{"text":"no type"}""") }
    }

    test("notices and normalized prompts round trip") {
        val notice = SessionEntry.Notice("n", "interrupted", "Interrupted", listOf(
            SessionEntry.UserMessage("", submissionId = "s"), SessionEntry.AssistantMessage("draft", "m"),
        ))
        assertEquals(notice, ProtocolJson.decodeFromString(SessionEntry.serializer(), ProtocolJson.encodeToString(SessionEntry.serializer(), notice)))
        val interactions = listOf(
            PendingInteraction.Approval(InteractionId("p"), ToolCallId("tool"), "shell", "{}", risk = Risk.High),
            PendingInteraction.Questions(InteractionId("q"), ToolCallId("tool"), "Form", listOf(Question("x", "X"))),
            PendingInteraction.HarnessApproval(InteractionId("a"), "Allow", null, listOf(ExternalApprovalOption("once", "Once", "allow_once"))),
            PendingInteraction.OpenLink(InteractionId("u"), "Sign in", "https://example.com/", "example.com"),
            PendingInteraction.Unsupported(InteractionId("x"), "Unsupported"),
            PendingInteraction.Connect(InteractionId("c"), ToolCallId("tool"), AgentId("a"), "server-1", site = "mcp.example.com"),
        )
        interactions.forEach { interaction ->
            val snapshot = ExecutionSnapshot(SessionId("s"), pending = listOf(interaction))
            assertEquals(snapshot, ProtocolJson.decodeFromString(ExecutionSnapshot.serializer(), ProtocolJson.encodeToString(ExecutionSnapshot.serializer(), snapshot)))
        }
        assertNull(ProtocolJson.decodeFromString(SessionEntry.UserMessage.serializer(), """{"text":"old"}""").submissionId)
    }

    test("session order uses known time then frozen legacy order") {
        val rows = listOf(
            SessionInfo(SessionId("uuid-z"), AgentId("a"), "Z", legacyOrder = 0),
            SessionInfo(SessionId("uuid-a"), AgentId("a"), "A", legacyOrder = 1),
            SessionInfo(SessionId("old"), AgentId("a"), "Old", createdAt = 10),
            SessionInfo(SessionId("new"), AgentId("a"), "New", createdAt = 20),
            SessionInfo(SessionId("tie-b"), AgentId("a"), "B"), SessionInfo(SessionId("tie-a"), AgentId("a"), "A"),
        )
        assertEquals(listOf("new", "old", "uuid-z", "uuid-a", "tie-a", "tie-b"), rows.sortedWith(SessionOrder).map { it.id.value })
    }

    test("interleaved external updates replace in place and commit by typed identity") {
        val call = SessionEntry.ToolCall(ToolCallId("t"), "shell", "{}")
        val result = SessionEntry.ToolResult(ToolCallId("t"), "shell", "done")
        val live = LiveState().on(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running))
            .on(AgentEvent.TextMessageContent("a", "first"))
            .on(AgentEvent.ExecutionEntryChanged(call))
            .on(AgentEvent.TextMessageContent("b", "second"))
            .on(AgentEvent.TextMessageContent("a", " updated"))
            .on(AgentEvent.ExecutionEntryChanged(result))
        assertEquals(listOf(SessionEntry.AssistantMessage("first updated", "a"), call, SessionEntry.AssistantMessage("second", "b"), result), live.entries)
        assertEquals(listOf(call, SessionEntry.AssistantMessage("second", "b"), result), live.on(SessionEntry.AssistantMessage("first updated", "a")).entries)
        assertEquals(listOf(SessionEntry.AssistantMessage("first updated", "a"), SessionEntry.AssistantMessage("second", "b"), result), live.on(call).entries)
        assertTrue(live.on(SessionEntry.Notice("n", "interrupted", "Draft", live.entries)).entries.isEmpty())
    }

    test("pending requests are independent and loss clears them") {
        val a = PendingInteraction.Unsupported(InteractionId("a"), "Unsupported")
        val b = a.copy(id = InteractionId("b"))
        val live = LiveState().on(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Running))
            .on(AgentEvent.InteractionRequested(a)).on(AgentEvent.InteractionRequested(b))
        assertEquals(SessionStatus.Waiting, live.status)
        assertEquals(listOf(b), live.on(AgentEvent.InteractionResolved(InteractionId("a"))).pending)
        assertEquals(emptyList(), live.on(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost)).pending)
        assertEquals(SessionStatus.Idle, live.on(AgentEvent.ExecutionPhaseChanged(ExecutionPhase.Lost)).status)
    }
}
