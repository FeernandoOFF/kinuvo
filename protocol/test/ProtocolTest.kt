package kinuvo.protocol

import de.infix.testBalloon.framework.core.testSuite
import kinuvo.protocol.approval.InteractionId
import kinuvo.protocol.approval.ApprovalDecision
import kinuvo.protocol.approval.InteractionAnswer
import kinuvo.protocol.approval.PendingInteraction
import kinuvo.protocol.approval.Question
import kinuvo.protocol.approval.RespondParams
import kinuvo.protocol.capability.ServerCapabilities
import kinuvo.protocol.device.ChatLink
import kinuvo.protocol.device.Links
import kinuvo.protocol.device.PairLink
import kinuvo.protocol.device.TailcatPayload
import kinuvo.protocol.device.Platform
import kinuvo.protocol.knowledge.KnowledgeSettings
import kinuvo.protocol.provider.ProviderOperations
import kinuvo.protocol.reflection.ReflectionResult
import kinuvo.protocol.routine.ActiveHours
import kinuvo.protocol.routine.Routine
import kinuvo.protocol.routine.RoutineOperations
import kinuvo.protocol.routine.RoutinesChanged
import kinuvo.protocol.routine.RunStatus
import kinuvo.protocol.routine.Trigger
import kinuvo.protocol.session.AgentEvent
import kinuvo.protocol.session.LiveState
import kinuvo.protocol.session.SessionChange
import kinuvo.protocol.session.SessionEntry
import kinuvo.protocol.session.SessionOperations
import kinuvo.protocol.session.SessionStatus
import kinuvo.protocol.session.SessionUpdate
import kinuvo.protocol.usage.RequestKind
import kinuvo.protocol.usage.RequestMetrics
import kinuvo.protocol.usage.Usage
import kinuvo.protocol.agent.AgentId
import kinuvo.protocol.session.SessionId
import kinuvo.protocol.session.RunId
import kinuvo.protocol.session.ToolCallId
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

val ProtocolTest by testSuite {
    test("server platform round trips and older servers default to unknown") {
        Platform.entries.forEach { platform ->
            val capabilities = ServerCapabilities("server", platform = platform)
            val encoded = ProtocolJson.encodeToString(ServerCapabilities.serializer(), capabilities)
            assertEquals(capabilities, ProtocolJson.decodeFromString(ServerCapabilities.serializer(), encoded))
        }
        assertEquals(Platform.Unknown, ProtocolJson.decodeFromString(ServerCapabilities.serializer(), """{"serverId":"old"}""").platform)
    }

    test("request measurements and context round trip with unknown cache fields") {
        val metrics = RequestMetrics("m1", 123, RequestKind.Reflection, "codex", "model", "high", 500, 100, 2000, 200, cachedTokens = 0)
        for (entry in listOf(SessionEntry.Context("runtime context"), SessionEntry.Measurement(metrics), SessionEntry.Outcome(report = true, summary = "Rent is due"),
            SessionEntry.Reflection("r1", 123, ReflectionResult(measurements = listOf(metrics))))) {
            assertEquals(entry, ProtocolJson.decodeFromString(SessionEntry.serializer(), ProtocolJson.encodeToString(SessionEntry.serializer(), entry)))
        }
        val empty = ProtocolJson.decodeFromString(ReflectionResult.serializer(), "{}")
        assertEquals(emptyList(), empty.measurements)
        assertEquals(null, metrics.copy(cachedTokens = null).cachedTokens)
    }

    test("frames and payloads round trip") {
        val event = SessionUpdate(AgentId("default"), SessionId("s1"), SessionChange.Item(AgentEvent.InteractionRequested(PendingInteraction.Approval(InteractionId("a1"), ToolCallId("c1"), "shell", "{}", "git status"))))
        val frame = Frame.Event(SessionOperations.Updates.name, ProtocolJson.encodeToJsonElement(SessionOperations.Updates.payload, event), 7)
        val text = ProtocolJson.encodeToString(Frame.serializer(), frame)
        val decoded = ProtocolJson.decodeFromString(Frame.serializer(), text) as Frame.Event
        assertEquals(event, ProtocolJson.decodeFromJsonElement(SessionOperations.Updates.payload, decoded.payload))
        assertEquals(7, decoded.seq)

        listOf(
            InteractionAnswer.Approval(ApprovalDecision.Deny("no")),
            InteractionAnswer.Questions(mapOf("a" to listOf("x"))),
            InteractionAnswer.Questions(null),
            InteractionAnswer.Harness(JsonObject(mapOf("optionId" to JsonPrimitive("once")))),
            InteractionAnswer.Harness(JsonNull),
            InteractionAnswer.Connect(true),
            InteractionAnswer.Connect(false, "denied"),
        ).forEach { answer ->
            val params = RespondParams(SessionId("s1"), InteractionId("c1"), answer)
            assertEquals(params, ProtocolJson.decodeFromString(RespondParams.serializer(), ProtocolJson.encodeToString(RespondParams.serializer(), params)))
        }
        val entry = SessionUpdate(AgentId("default"), SessionId("s1"), SessionChange.Entry(3, SessionEntry.Activation("tdd", "x")))
        assertEquals(entry, ProtocolJson.decodeFromJsonElement(SessionOperations.Updates.payload, ProtocolJson.encodeToJsonElement(SessionOperations.Updates.payload, entry)))
        val usage = Usage("codex", listOf(Usage.Window("primary", 42.0, 300)))
        assertEquals(usage, ProtocolJson.decodeFromJsonElement(ProviderOperations.Usage.payload, ProtocolJson.encodeToJsonElement(ProviderOperations.Usage.payload, usage)))
        val routines = RoutinesChanged(AgentId("default"), listOf(
            Routine("r1", AgentId("default"), "Brief", "Summarize", Trigger.Cron("0 9 * * *"), "Europe/Dublin", activeHours = ActiveHours("08:00", "22:00")),
            Routine("r2", AgentId("default"), "Call", "Remind", Trigger.Once(1_790_000_000_000), "UTC", sessionId = SessionId("s1"), lastStatus = RunStatus.Error, lastError = "x"),
        ))
        assertEquals(routines, ProtocolJson.decodeFromJsonElement(RoutineOperations.RoutinesChanged.payload, ProtocolJson.encodeToJsonElement(RoutineOperations.RoutinesChanged.payload, routines)))
    }

    test("reflection prompt settings round trip and unset prompts use the default") {
        val settings = KnowledgeSettings(reflectionPrompt = "Remember lasting preferences.")
        assertEquals(settings, ProtocolJson.decodeFromString(KnowledgeSettings.serializer(), ProtocolJson.encodeToString(KnowledgeSettings.serializer(), settings)))
        assertEquals(null, ProtocolJson.decodeFromString(KnowledgeSettings.serializer(), "{}").reflectionPrompt)
    }

    test("open form makes the session wait") {
        val asked = AgentEvent.InteractionRequested(PendingInteraction.Questions(InteractionId("q1"), ToolCallId("c1"), null, listOf(Question("a", "A"))))
        val live = LiveState().on(AgentEvent.RunStarted(RunId("r1"))).on(asked)
        assertEquals(SessionStatus.Waiting, live.status)
        assertEquals(SessionStatus.Running, live.on(AgentEvent.InteractionResolved(InteractionId("q1"))).status)
        assertEquals(emptyList(), live.on(AgentEvent.RunFinished(RunId("r1"))).pending)
    }

    test("live state folds deltas and clears as entries land") {
        val approval = AgentEvent.InteractionRequested(PendingInteraction.Approval(InteractionId("a1"), ToolCallId("c1"), "shell", "{}", null))
        val live = listOf(
            AgentEvent.RunStarted(RunId("r1")),
            AgentEvent.ThinkingContent("m1", "hm"),
            AgentEvent.TextMessageContent("m1", "he"),
            AgentEvent.TextMessageContent("m1", "llo"),
            approval,
        ).fold(LiveState()) { s, e -> s.on(e) }
        assertEquals(LiveState(running = true, messageId = "m1", text = "hello", reasoning = "hm", pending = listOf(approval.interaction)), live)
        assertEquals(LiveState(running = true, messageId = "m1", pending = listOf(approval.interaction)), live.on(SessionEntry.Reasoning("hm")).on(SessionEntry.AssistantMessage("hello")))
        assertEquals(LiveState(messageId = "m1", text = "hello", reasoning = "hm"), live.on(AgentEvent.RunFinished(RunId("r1"))))
    }

    test("reflection runs independently and round trips") {
        val started = AgentEvent.ReflectionStarted("reflection-1")
        assertEquals(started, ProtocolJson.decodeFromString(AgentEvent.serializer(), ProtocolJson.encodeToString(AgentEvent.serializer(), started)))
        val live = LiveState().on(started)
        assertEquals(SessionStatus.Idle, live.status)
        val chatting = live.on(AgentEvent.RunStarted(RunId("r1")))
        assertEquals("reflection-1", chatting.reflectionId)
        assertEquals("reflection-1", chatting.on(AgentEvent.RunFinished(RunId("r1"))).reflectionId)
        val entry = SessionEntry.Reflection("reflection-1", 123, ReflectionResult(knowledge = 1, memory = 2, userNotes = 3))
        assertEquals(entry, ProtocolJson.decodeFromString(SessionEntry.serializer(), ProtocolJson.encodeToString(SessionEntry.serializer(), entry)))
        assertEquals(6, entry.result.total)
        assertEquals(null, chatting.on(entry).reflectionId)
        assertEquals(SessionStatus.Running, chatting.on(entry).status)
    }

    test("pair links round trip") {
        assertEquals(PairLink("http://192.168.1.5:8787", "123456"), Links.parsePair(Links.pair("http://192.168.1.5:8787", "123456")))
        assertEquals(PairLink("https://kinuvo.ts.net", "123456"), Links.parsePair(Links.webPair("https://kinuvo.ts.net/", "123456")))
        assertEquals(PairLink("http://10.0.0.2:8787", "654321"), Links.parsePair("http://10.0.0.2:8787/index.html#pair=654321"))
        assertEquals(null, Links.parsePair("kinuvo://pair?server=x&code=12;rm"))
        assertEquals(null, Links.parsePair("http://10.0.0.2:8787/"))
        assertEquals(null, Links.parsePair("kinuvo://chat/kai"))
    }

    test("server link invites are bare or links") {
        val invite = "kinuvo1:" + "aB3_-".repeat(8)
        assertEquals("kinuvo://link?tailcat=${invite.replace(":", "%3A")}", Links.tailcatLink(invite))
        assertEquals(invite, Links.parseTailcatLink(Links.tailcatLink(invite)))
        assertEquals(invite, Links.parseTailcatLink("  $invite\n"))
        assertEquals(null, Links.parseTailcatLink("kinuvo://link?tailcat=nope"))
        assertEquals(null, Links.parseTailcatLink("kinuvo://link?server=x"))
        assertEquals(null, Links.parseTailcatLink("https://example.com/ws"))
        assertEquals(null, Links.parseTailcatLink(Links.tailcatPair(invite)))
        assertFailsWith<IllegalArgumentException> { Links.tailcatLink("nope") }
        assertEquals(null, Links.parsePair(Links.tailcatLink(invite)))
    }

    test("tailcat payloads keep device invites compatible") {
        assertEquals(TailcatPayload("123456"), ProtocolJson.decodeFromString(TailcatPayload.serializer(), """{"code":"123456"}"""))
        assertEquals("""{"code":"123456"}""", ProtocolJson.encodeToString(TailcatPayload.serializer(), TailcatPayload("123456")))
        val link = ProtocolJson.encodeToString(TailcatPayload.serializer(), TailcatPayload(link = "secret"))
        assertEquals("secret", ProtocolJson.decodeFromString(TailcatPayload.serializer(), link).link)
        assertEquals("", ProtocolJson.decodeFromString(TailcatPayload.serializer(), link).code)
    }

    test("chat links round trip") {
        assertEquals(ChatLink(AgentId("kai"), SessionId("20261005-1200-ab12")), Links.parseChat(Links.chat(AgentId("kai"), SessionId("20261005-1200-ab12"))))
        assertEquals(ChatLink(AgentId("kai")), Links.parseChat("kinuvo://chat/kai"))
        assertEquals(ChatLink(AgentId("kai"), SessionId("s1"), "4f1c-9a"), Links.parseChat(Links.chat(AgentId("kai"), SessionId("s1"), "4f1c-9a")))
        assertEquals(ChatLink(AgentId("kai"), serverId = "4f1c-9a"), Links.parseChat("kinuvo://chat/kai?server=4f1c-9a"))
        assertEquals(null, Links.parseChat("kinuvo://chat/kai?server=a/b"))
        assertEquals(null, Links.parseChat("kinuvo://chat/../etc"))
        assertEquals(null, Links.parseChat("https://chat/kai"))
    }
}
